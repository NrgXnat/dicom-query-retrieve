/*
 * dicom-query-retrieve: org.nrg.xnatx.dqr.events.PacsDequeueThread
 * XNAT http://www.xnat.org
 * Copyright (c) 2005-2020, Washington University School of Medicine
 * All Rights Reserved
 *
 * Released under the Simplified BSD.
 */

package org.nrg.xnatx.dqr.events;

import static java.lang.Math.max;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.apache.velocity.VelocityContext;
import org.apache.velocity.context.Context;
import org.nrg.config.services.ConfigService;
import org.nrg.framework.constants.Scope;
import org.nrg.framework.exceptions.NrgServiceRuntimeException;
import org.nrg.mail.services.MailService;
import org.nrg.xdat.om.XnatMrsessiondata;
import org.nrg.xdat.preferences.SiteConfigPreferences;
import org.nrg.xdat.security.helpers.Users;
import org.nrg.xdat.security.user.XnatUserProvider;
import org.nrg.xdat.services.StudyRoutingService;
import org.nrg.xdat.turbine.utils.AdminUtils;
import org.nrg.xdat.turbine.utils.TurbineUtils;
import org.nrg.xft.event.EventDetails;
import org.nrg.xft.event.EventUtils;
import org.nrg.xft.event.persist.PersistentWorkflowI;
import org.nrg.xft.event.persist.PersistentWorkflowUtils;
import org.nrg.xft.security.UserI;
import org.nrg.xnat.archive.Operation;
import org.nrg.xnat.helpers.editscript.DicomEdit;
import org.nrg.xnat.helpers.prearchive.PrearcDatabase;
import org.nrg.xnat.helpers.prearchive.PrearcUtils;
import org.nrg.xnat.helpers.prearchive.SessionData;
import org.nrg.xnat.helpers.prearchive.SessionDataTriple;
import org.nrg.xnat.services.messaging.prearchive.PrearchiveOperationRequest;
import org.nrg.xnat.task.AbstractXnatRunnable;
import org.nrg.xnatx.dqr.dicom.RetrieveLevel;
import org.nrg.xnatx.dqr.domain.entities.ExecutedPacsRequest;
import org.nrg.xnatx.dqr.domain.entities.PacsAvailability;
import org.nrg.xnatx.dqr.domain.entities.PacsRequest;
import org.nrg.xnatx.dqr.domain.entities.QueuedPacsRequest;
import org.nrg.xnatx.dqr.exceptions.StudyRoutedToOtherProjectException;
import org.nrg.xnatx.dqr.preferences.DqrPreferences;
import org.nrg.xnatx.dqr.services.*;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Created by mike on 1/23/18.
 */
@Slf4j
public class PacsDequeueThread extends AbstractXnatRunnable {
    private static final String PREARCHIVE_SCREEN                          = "app/template/XDATScreen_prearchives.vm";

    public PacsDequeueThread(final Long pacsId, final PacsThreads threads, final DicomQueryRetrieveService dqrService, final PacsService pacsService, final QueuedPacsRequestService queuedPacsRequestService, final ExecutedPacsRequestService executedPacsRequestService, final PacsAvailabilityService pacsAvailabilityService, final StudyRoutingService studyRoutingService, final DqrPreferences dqrPreferences, final SiteConfigPreferences siteConfigPreferences, final ConfigService configService, final MailService mailService, final XnatUserProvider primaryAdminUserProvider) {
        log.debug("Initializing the PACS dequeue thread job");
        _pacsId = pacsId;
        _threads = threads;
        _dqrService = dqrService;
        _pacsService = pacsService;
        _queuedPacsRequestService = queuedPacsRequestService;
        _executedPacsRequestService = executedPacsRequestService;
        _pacsAvailabilityService = pacsAvailabilityService;
        _studyRoutingService = studyRoutingService;
        _dqrPreferences = dqrPreferences;
        _siteConfigPreferences = siteConfigPreferences;
        _configService = configService;
        _mailService = mailService;
        _primaryAdminUserProvider = primaryAdminUserProvider;
    }

    @Override
    public void runTask() {
        try {
            log.debug("Executing PACS dequeue thread function for PACS {}", _pacsId);
            final UserI admin = _primaryAdminUserProvider.get();
            if (!_dqrService.ping(admin, _pacsService.retrieve(_pacsId))) {
                log.debug("PACS {} is not reachable. Exiting dequeue thread.", _pacsId);
                return;
            }
            while (true) {
                final Optional<PacsAvailability> getAvailability = _pacsAvailabilityService.findAvailableNow(_pacsId);
                if (!getAvailability.isPresent()) {
                    break;
                }
                final PacsAvailability availability = getAvailability.get();
                if (_threads.isOversubscribed(_pacsId, availability.getThreads())) {
                    synchronized (OVERSUBSCRIBED_THREADS_LOCK) {
                        // Double-checked locking to avoid race condition
                        // Maybe this thread was blocked at the sync point for a while, and in the meantime another
                        //  thread has already stopped itself and we are no longer oversubscribed.
                        if (_threads.isOversubscribed(_pacsId, availability.getThreads())) {
                            log.debug("PACS {} is oversubscribed. Stopping thread.", _pacsId);
                            break;
                        }
                    }
                }

                boolean failed = false;
                final String priorStatus;//maintain prior status in case the operation fails and we need to roll back.
                final QueuedPacsRequest request;
                synchronized (QUEUE_LOCK) {
                    final List<QueuedPacsRequest> requests = _queuedPacsRequestService.getQueuedOrFailedForPacsOrderedByPriorityAndDate(_pacsId);
                    if (requests.isEmpty()) {
                        break;
                    }
                    request = requests.get(0);
                    priorStatus=request.getStatus();
                    request.setStatus(PacsRequest.PROCESSING_STATUS_TEXT);
                    _queuedPacsRequestService.update(request);
                }

                      long         requestTimeInMilliseconds = 0;
                final String       studyInstanceUid          = request.getStudyInstanceUid();
                final List<String> seriesIds                 = request.getSeriesIds();
                final String       projectId                 = request.getXnatProject();
                final String       username                  = request.getUsername();
                final UserI        user                      = Users.getUser(username);


                final ExecutedPacsRequest pacsRequest = ExecutedPacsRequest.builder()
                                                                           .pacsId(_pacsId)
                                                                           .username(username)
                                                                           .xnatProject(projectId)
                                                                           .studyInstanceUid(studyInstanceUid)
                                                                           .seriesIds(seriesIds)
                                                                           .destinationAeTitle(request.getDestinationAeTitle())
                                                                           .status(PacsRequest.ISSUED_STATUS_TEXT)
                                                                           .executedTime(new Date())
                                                                           .queuedTime(request.getQueuedTime())
                                                                           .studyDate(request.getStudyDate())
                                                                           .studyId(request.getStudyId())
                                                                           .accessionNumber(request.getAccessionNumber())
                                                                           .patientName(request.getPatientName())
                                                                           .requestId(request.getRequestId())
                                                                           .subjectLabel(request.getSubjectLabel())
                                                                           .experimentLabel(request.getExperimentLabel())
                                                                           .build();
                // Carried over from the queued request rather than resolved again, so that the
                // history records the level the request was actually queued at.
                pacsRequest.setRetrieveLevel(request.getRetrieveLevel());
                try {
                    final String adminUsername = admin.getUsername();
                    final String studyId       = request.getStudyInstanceUid();
                    final String anonScript    = request.getRemappingScript();
                    final String path          = "/studies/" + studyId;
                    log.debug("User {} is setting {} script for project {}", adminUsername, DicomEdit.ToolName, studyId);
                    if (anonScript != null) {
                        if (studyId == null) {
                            _configService.replaceConfig(adminUsername, "", DicomEdit.ToolName, path, anonScript);
                        } else {
                            _studyRoutingService.close(studyId);
                            _configService.replaceConfig(adminUsername, "", DicomEdit.ToolName, path, anonScript, Scope.Site, studyId);
                            _configService.enable(adminUsername, "", DicomEdit.ToolName, path, Scope.Site, studyId);
                        }
                    }

                    _executedPacsRequestService.create(pacsRequest);

                    final StopWatch stopWatch = StopWatch.createStarted();
                    try {
                        _dqrService.importFromPacsRequest(pacsRequest, user);
                    } finally {
                        stopWatch.stop();
                        requestTimeInMilliseconds = stopWatch.getTime();
                    }

                    request.setStatus(PacsRequest.ISSUED_STATUS_TEXT);
                    _queuedPacsRequestService.update(request);

                    closeRequest(request);

                    if (!submitPrearchiveSessionRebuildRequest(pacsRequest, studyInstanceUid, projectId, user)) {
                        // The C-MOVE reported success but no files landed in the prearchive (e.g. an empty or
                        // undelivered move). The request was marked FAILED; record it as a failure here so we
                        // don't send a success notification and the workflow entry is saved as failed.
                        failed = true;
                    }
                } catch (Exception e) {
                    log.error("REQ {} - Error executing PACS import request.", request.getId(), e);
                    failed = true;

                    pacsRequest.setStatus(PacsRequest.FAILED_STATUS_TEXT);
                    final Throwable rootCause = ExceptionUtils.getRootCause(e);
                    pacsRequest.setErrorMessage(rootCause != null ? rootCause.getMessage() : e.getMessage());
                    _executedPacsRequestService.update(pacsRequest);

                    // Nothing was requested from the PACS if the study is routed to another project, so a session in
                    // the prearchive isn't left over from this request. Retrying would hold up the queue until that
                    // routing is cleared, so the request fails straight away.
                    final boolean routedElsewhere = e instanceof StudyRoutedToOtherProjectException;

                    // Remove any existing session data from prearchive
                    if (!routedElsewhere) {
                        deleteStudyDataFromPrearchive(studyInstanceUid, projectId);
                    }

                    final Integer attempts = Optional.ofNullable(request.getRetries()).orElse(0) + 1;

                    final Integer maxAttempts = Integer.parseInt(_dqrPreferences.getDqrMaxPacsRequestAttempts());

                    if (!routedElsewhere && attempts < maxAttempts){
                        log.debug("REQ {} - Retry request ({} of {} attempts)", request.getId(), attempts, maxAttempts);

                        //rollback to prior state
                        request.setRetries(attempts);
                        request.setStatus(priorStatus);
                        _queuedPacsRequestService.update(request);

                        final long sleepTimeMillisecondsFromAvailability = calculateSleepTimeMillisecondsFromAvailability(requestTimeInMilliseconds, availability);
                        final long sleepTimeMillisecondsFromDqrSettings = TimeUnit.MILLISECONDS.convert(Long.parseLong(_dqrPreferences.getDqrWaitToRetryRequestInSeconds()), TimeUnit.SECONDS);
                        log.debug("PACS {} - Will sleep for max of {} ms from availability and {} ms from DQR retry setting",
                                _pacsId, sleepTimeMillisecondsFromAvailability, sleepTimeMillisecondsFromDqrSettings);

                        sleep(max(sleepTimeMillisecondsFromAvailability, sleepTimeMillisecondsFromDqrSettings));

                        return;
                    } else {
                        log.debug("REQ {} - Failing request after {} attempts", request.getId(), attempts);
                        closeRequest(request);
                    }
                }

                if (StringUtils.isBlank(projectId)) {
                    log.debug("Completed DICOM request for study {} with no project assignment.", studyInstanceUid);
                } else {
                    log.debug("Completed DICOM request for study {}  assigned to project {}.", studyInstanceUid, projectId);
                }

                if (!failed) {
                    //this seemed like it was notifying success no matter what
                    sendNotification(user, pacsRequest);
                }

                saveWorkflowEntry(user, pacsRequest, failed);

                final long sleepTimeMillisecondsFromAvailability = calculateSleepTimeMillisecondsFromAvailability(requestTimeInMilliseconds, availability);
                sleep(sleepTimeMillisecondsFromAvailability);
            }
        } catch (Throwable exception) {
            log.error("Error executing a request for PACS {} from the queue.", _pacsId, exception);
        } finally {
            log.debug("Ending PacsDequeueThread for PACS {}", _pacsId);
            _threads.decrement(_pacsId);
        }
    }

    long calculateSleepTimeMillisecondsFromAvailability(final long requestTimeMilliseconds, final PacsAvailability availability) {
        final long nominalUtilizationPercent = availability.getUtilizationPercent();
        final long sleepTimeMillisecondsFromAvailability = (long) ((((double) 100 / (double) nominalUtilizationPercent) - 1) * requestTimeMilliseconds);

        log.debug("PACS {} - Ran for {} ms. Should sleep for {} ms to maintain {}% utilization",
                _pacsId, requestTimeMilliseconds, sleepTimeMillisecondsFromAvailability, nominalUtilizationPercent);

        // The pause is proportional to how long the last request took, which was fine when every
        // request was a single series. A whole-study retrieve can run for many minutes, and at a
        // low utilization setting that multiplies into hours of a queue thread doing nothing, so
        // the pause is bounded.
        final long maximumSleepMilliseconds = _dqrPreferences.getDqrMaxThrottleSleepMs();
        if (maximumSleepMilliseconds > 0 && sleepTimeMillisecondsFromAvailability > maximumSleepMilliseconds) {
            log.info("PACS {} - Capping the {} ms utilization pause at the configured maximum of {} ms. Utilization will run above the configured {}% until the queue catches up.",
                    _pacsId, sleepTimeMillisecondsFromAvailability, maximumSleepMilliseconds, nominalUtilizationPercent);
            return maximumSleepMilliseconds;
        }

        return sleepTimeMillisecondsFromAvailability;
    }

    private void sleep(final long sleepTimeMilliseconds) {
        log.debug("PACS {} - Sleeping for {} ms", _pacsId, sleepTimeMilliseconds);
        try {
            TimeUnit.MILLISECONDS.sleep(sleepTimeMilliseconds);
        } catch (InterruptedException ex) {
            log.debug("PACS {} - Thread interrupted while sleeping.", _pacsId);
            Thread.currentThread().interrupt();
            throw new NrgServiceRuntimeException("Thread interrupted while sleeping.", ex);
        }
        log.debug("PACS {} - Slept for {} ms", _pacsId, sleepTimeMilliseconds);
    }

    private void closeRequest(final QueuedPacsRequest request){
        try {
            _queuedPacsRequestService.delete(request.getId());
        } catch (Exception ex) {
            log.error("Error removing PACS import request from queue.", ex);
        }
    }

    private void sendNotification(final UserI user, final ExecutedPacsRequest request){
        // A study-level retrieve has no series list to enumerate: the whole study was requested,
        // and which series that turned out to be isn't known until the data arrives.
        final boolean      wholeStudy = request.getRetrieveLevel() == RetrieveLevel.STUDY;
        final List<String> seriesIds  = request.getSeriesIds();

        final Context context = new VelocityContext();
        context.put("prearchive", StringUtils.appendIfMissing(_siteConfigPreferences.getSiteUrl(), "/") + PREARCHIVE_SCREEN);
        context.put("seriesIds", seriesIds);
        context.put("wholeStudy", wholeStudy);
        context.put("studyInstanceUid", request.getStudyInstanceUid());

        try {

            final String adminEmail = _siteConfigPreferences.getAdminEmail();
            context.put("adminEmail", adminEmail);
            context.put("pacs", _pacsService.retrieve(_pacsId));
            if (_dqrPreferences.getNotifyAdminOnImport()) {
                final String subject = notificationSubject(request, TurbineUtils.GetSystemName());
                _mailService.sendHtmlMessage(adminEmail, user.getEmail(), adminEmail, subject, AdminUtils.populateVmTemplate(context, "/screens/dqr/email/SeriesRequested.vm"));
            }
        } catch (Exception exception) {
            log.warn("User {} requested DICOM data, but an error occurred sending the notification email.", user.getUsername(), exception);
        }
    }

    /**
     * Builds the subject line for the import notification. A study-level request has no series to
     * count, so it names what was actually asked for instead.
     *
     * @param request    The request that was carried out.
     * @param systemName The name of this XNAT system.
     *
     * @return The subject line for the notification email.
     */
    static String notificationSubject(final ExecutedPacsRequest request, final String systemName) {
        return request.getRetrieveLevel() == RetrieveLevel.STUDY
               ? String.format(STUDY_SUBJECT_FORMAT, systemName)
               : String.format(SUBJECT_FORMAT, systemName, request.getSeriesIds().size());
    }

    public void saveWorkflowEntry(final UserI user, final ExecutedPacsRequest request, final boolean failed) throws Exception {
        final String studyInstanceUid = request.getStudyInstanceUid();
        final EventDetails eventDetails = EventUtils.newEventInstance(EventUtils.CATEGORY.DATA, EventUtils.TYPE.PROCESS, "IMPORT_FROM_PACS_REQUEST");
        eventDetails.setComment(request.getRetrieveLevel() == RetrieveLevel.STUDY
                                ? "Entire study: " + studyInstanceUid
                                : "Series: " + request.getSeriesIds());
        PersistentWorkflowI wrk = PersistentWorkflowUtils.buildOpenWorkflow(user, XnatMrsessiondata.SCHEMA_ELEMENT_NAME, studyInstanceUid, request.getXnatProject(), eventDetails);
        assert wrk != null;
        if(failed){
            PersistentWorkflowUtils.fail(wrk, wrk.buildEvent());
        }else{
            PersistentWorkflowUtils.complete(wrk, wrk.buildEvent());
        }
    }

    private List<SessionDataTriple> findPrearchiveSessions(final String studyInstanceUid, final String project) throws Exception {
        return PrearcDatabase.getSessionByUID(studyInstanceUid)
                .stream()
                .filter(sessionData -> StringUtils.equals(project, sessionData.getProject()))
                .map(SessionData::getSessionDataTriple)
                .collect(Collectors.toList());
    }

    private void deleteStudyDataFromPrearchive(final String studyInstanceUid, final String project) {
        if (StringUtils.isBlank(project)) {
            log.warn("Not attempting to remove prearchive session for study {} because no project was specified. This may lead to incomplete data being archived.", studyInstanceUid);
            return;
        }
        try {
            final List<SessionDataTriple> prearcSessions = findPrearchiveSessions(studyInstanceUid, project);

            if (prearcSessions.isEmpty()) {
                return;
            } else if (prearcSessions.size() > 1) {
                log.warn("Not attempting to remove prearchive sessions for study {} and project {} because {} were found. This may lead to incomplete data being archived.", studyInstanceUid, project, prearcSessions.size());
                return;
            }

            log.debug("Removing prearchive session {} for study {}.", prearcSessions.get(0), studyInstanceUid);

            // Attempt to delete session
            final Map<SessionDataTriple, Boolean> deletionStatus = PrearcDatabase.deleteSession(prearcSessions);

            // Log deletion results
            for (final Map.Entry<SessionDataTriple, Boolean> statusEntry : deletionStatus.entrySet()) {
                final SessionDataTriple sessionDataTriple = statusEntry.getKey();
                if (Boolean.FALSE.equals(statusEntry.getValue())) {
                    log.warn("Failed to remove prearchive session {} for study {}", sessionDataTriple, studyInstanceUid);
                } else {
                    log.debug("Removed prearchive session {} for study {}", sessionDataTriple, studyInstanceUid);
                }
            }
        } catch (Exception e) {
            log.warn("Failed to remove prearchive sessions for study {}", studyInstanceUid, e);
        }
    }

    /**
     * Submits a request to rebuild the prearchive session for a completed PACS import.
     *
     * @return {@code false} if zero files were received for the study, in which case {@code pacsRequest}
     *         is marked FAILED; {@code true} otherwise (a single session was found and a rebuild queued,
     *         multiple sessions were found, no project was supplied, or the rebuild could not be submitted).
     */
    private boolean submitPrearchiveSessionRebuildRequest(final ExecutedPacsRequest pacsRequest, final String studyInstanceUid, final String project, final UserI user) {
        if (StringUtils.isBlank(project)) {
            log.debug("Not attempting to rebuild session for study {} because no project was specified.", studyInstanceUid);
            return true;
        }
        try {
            final List<SessionDataTriple> prearcSessions = findPrearchiveSessions(studyInstanceUid, project);

            if (prearcSessions.isEmpty()) {
                // The C-MOVE returned success but nothing landed in the prearchive (e.g. an empty or
                // undelivered move). Mark the request FAILED so downstream orchestration can detect it,
                // rather than leaving it ISSUED and silently stalling the study.
                final String message = String.format("Received zero files for study %s in project %s", studyInstanceUid, project);
                log.warn(message);
                pacsRequest.setStatus(PacsRequest.FAILED_STATUS_TEXT);
                pacsRequest.setErrorMessage(message);
                _executedPacsRequestService.update(pacsRequest);
                return false;
            }

            if (prearcSessions.size() > 1) {
                log.warn("Cannot build session. {} prearchive sessions found for study {} in project {}.", prearcSessions.size(), studyInstanceUid, project);
                return true;
            }

            final SessionDataTriple prearcSession = prearcSessions.get(0);

            log.debug("Submitting request to rebuild prearchive session {} for study {} in project {}", prearcSession, studyInstanceUid, project);

            final PrearchiveOperationRequest request = new PrearchiveOperationRequest(user, Operation.Rebuild, prearcSession);
            PrearcUtils.queuePrearchiveOperation(request);
            return true;
        } catch (Exception e) {
            log.warn("Failed to submit request to rebuild prearchive session for study {} in project {}", studyInstanceUid, project, e);
            return true;
        }
    }

    private final static Object QUEUE_LOCK     = new Object();
    private final static Object OVERSUBSCRIBED_THREADS_LOCK     = new Object();
    private final static String SUBJECT_FORMAT       = "[%s] %d selected DICOM series requested";
    private final static String STUDY_SUBJECT_FORMAT = "[%s] Complete DICOM study requested";

    private final Long                       _pacsId;
    private final PacsThreads               _threads;
    private final DicomQueryRetrieveService _dqrService;
    private final PacsService               _pacsService;
    private final QueuedPacsRequestService  _queuedPacsRequestService;
    private final ExecutedPacsRequestService _executedPacsRequestService;
    private final PacsAvailabilityService    _pacsAvailabilityService;
    private final StudyRoutingService        _studyRoutingService;
    private final DqrPreferences             _dqrPreferences;
    private final SiteConfigPreferences      _siteConfigPreferences;
    private final ConfigService              _configService;
    private final MailService                _mailService;
    private final XnatUserProvider           _primaryAdminUserProvider;
}
