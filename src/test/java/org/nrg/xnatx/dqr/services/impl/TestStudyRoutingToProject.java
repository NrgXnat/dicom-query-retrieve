package org.nrg.xnatx.dqr.services.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.nrg.config.services.ConfigService;
import org.nrg.dcm.scp.DicomSCPInstance;
import org.nrg.dcm.scp.DicomSCPManager;
import org.nrg.xdat.entities.StudyRouting;
import org.nrg.xdat.security.user.XnatUserProvider;
import org.nrg.xdat.services.StudyRoutingService;
import org.nrg.xft.security.UserI;
import org.nrg.xnat.archive.services.DirectArchiveSessionHibernateService;
import org.nrg.xnat.helpers.prearchive.PrearcDatabase;
import org.nrg.xnat.helpers.prearchive.SessionData;
import org.nrg.xnat.processor.services.ArchiveProcessorInstanceService;
import org.nrg.xnatx.dqr.dicom.RetrieveLevel;
import org.nrg.xnatx.dqr.domain.Study;
import org.nrg.xnatx.dqr.domain.entities.ExecutedPacsRequest;
import org.nrg.xnatx.dqr.domain.entities.Pacs;
import org.nrg.xnatx.dqr.exceptions.DqrException;
import org.nrg.xnatx.dqr.exceptions.StudyRoutedToOtherProjectException;
import org.nrg.xnatx.dqr.services.ExecutedPacsRequestService;
import org.nrg.xnatx.dqr.services.PacsClientRoutingService;
import org.nrg.xnatx.dqr.services.PacsClientService;
import org.nrg.xnatx.dqr.services.PacsService;
import org.nrg.xnatx.dqr.services.QueuedPacsRequestService;
import org.nrg.xnatx.dqr.services.impl.basic.BasicDicomQueryRetrieveService;
import org.springframework.jms.core.JmsTemplate;

import java.sql.SQLException;
import java.util.Collections;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * XNAT files incoming images by the study's routing and won't replace a routing that exists. An
 * import into a second project must therefore replace one that an earlier request left behind, and
 * must not start if the routing was made by anything else or is still in use.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TestStudyRoutingToProject {
    private static final String STUDY_UID      = "1.2.3";
    private static final String PROJECT        = "projectB";
    private static final String OTHER_PROJECT  = "projectA";
    private static final String USERNAME       = "someone";
    private static final String OTHER_USERNAME = "someone else";
    private static final String AE_TITLE       = "XNAT";

    @Mock private DicomSCPManager                      dicomSCPManager;
    @Mock private DicomSCPInstance                     dicomSCPInstance;
    @Mock private QueuedPacsRequestService             queuedPacsRequestService;
    @Mock private ConfigService                        configService;
    @Mock private StudyRoutingService                  studyRoutingService;
    @Mock private PacsService                          pacsService;
    @Mock private JmsTemplate                          jmsTemplate;
    @Mock private ArchiveProcessorInstanceService      archiveProcessorInstanceService;
    @Mock private XnatUserProvider                     userProvider;
    @Mock private PacsClientRoutingService             pacsClientRoutingService;
    @Mock private PacsClientService                    pacsClientService;
    @Mock private ExecutedPacsRequestService           executedPacsRequestService;
    @Mock private DirectArchiveSessionHibernateService directArchiveSessionService;
    @Mock private UserI                                user;

    private BasicDicomQueryRetrieveService service;

    @BeforeEach
    void setUp() {
        final Pacs pacs = Pacs.builder().host("pacs.xnat.org").queryRetrievePort(4242).aeTitle("PACS").label("Pacs").queryable(true).build();
        when(pacsService.retrieve(any(Long.class))).thenReturn(pacs);
        when(pacsClientRoutingService.getPacsClientService(pacs)).thenReturn(pacsClientService);
        when(dicomSCPInstance.isEnabled()).thenReturn(true);
        when(dicomSCPInstance.getAeTitle()).thenReturn(AE_TITLE);
        when(dicomSCPManager.getDicomSCPInstances()).thenReturn(Collections.singletonMap(AE_TITLE, dicomSCPInstance));

        service = new BasicDicomQueryRetrieveService(dicomSCPManager, queuedPacsRequestService, configService,
                studyRoutingService, pacsService, jmsTemplate, archiveProcessorInstanceService, userProvider,
                pacsClientRoutingService, executedPacsRequestService, directArchiveSessionService);
    }

    @Test
    void aStudyWithNoRoutingIsAssignedAndRetrieved() throws Exception {
        when(studyRoutingService.assign(STUDY_UID, PROJECT, null, null, USERNAME)).thenReturn(true);

        importStudy();

        verifyRetrieved();
        verify(studyRoutingService, never()).close(any());
    }

    @Test
    void aRetryKeepsItsOwnRouting() throws Exception {
        routedTo(PROJECT);

        importStudy();

        verifyRetrieved();
        verify(studyRoutingService, never()).close(any());
        verifyNoInteractions(executedPacsRequestService, queuedPacsRequestService, directArchiveSessionService);
    }

    @Test
    void aRoutingLeftByAFinishedRequestIsReplacedBeforeRetrieving() throws Exception {
        routedTo(OTHER_PROJECT);
        when(studyRoutingService.assign(STUDY_UID, PROJECT, null, null, USERNAME)).thenReturn(false, true);

        try (MockedStatic<PrearcDatabase> prearchive = mockStatic(PrearcDatabase.class)) {
            // A session this project already has doesn't count as another project's import
            prearchive.when(() -> PrearcDatabase.getSessionByUID(STUDY_UID)).thenReturn(Collections.singletonList(session(PROJECT)));
            importStudy();
        }

        final InOrder inOrder = inOrder(studyRoutingService, pacsClientService);
        inOrder.verify(studyRoutingService).close(STUDY_UID);
        inOrder.verify(studyRoutingService).assign(STUDY_UID, PROJECT, null, null, USERNAME);
        inOrder.verify(pacsClientService).importStudy(any(), eq(user), any(Study.class), eq(AE_TITLE));
    }

    @Test
    void aRoutingThatNoPacsRequestMadeIsLeftAlone() throws Exception {
        // Set through the XNAT API, for example. Nothing in the queue or the prearchive shows that it's needed.
        routedTo(OTHER_PROJECT);
        when(executedPacsRequestService.wasExecuting(any(), any(), any(), any())).thenReturn(false);

        try (MockedStatic<PrearcDatabase> prearchive = mockStatic(PrearcDatabase.class)) {
            prearchive.when(() -> PrearcDatabase.getSessionByUID(STUDY_UID)).thenReturn(Collections.emptyList());
            assertRefused();
        }
    }

    @Test
    void aStudyAnotherProjectHasInTheQueueIsNotRetrieved() throws Exception {
        routedTo(OTHER_PROJECT);
        when(queuedPacsRequestService.exists("studyInstanceUid", STUDY_UID, "xnatProject", OTHER_PROJECT)).thenReturn(true);

        assertRefused();
    }

    @Test
    void aStudyAnotherProjectIsDirectArchivingIsNotRetrieved() throws Exception {
        routedTo(OTHER_PROJECT);
        when(directArchiveSessionService.exists("tag", STUDY_UID, "project", OTHER_PROJECT)).thenReturn(true);

        assertRefused();
    }

    @Test
    void aStudyAnotherProjectHasInThePrearchiveIsNotRetrieved() throws Exception {
        routedTo(OTHER_PROJECT);

        try (MockedStatic<PrearcDatabase> prearchive = mockStatic(PrearcDatabase.class)) {
            prearchive.when(() -> PrearcDatabase.getSessionByUID(STUDY_UID)).thenReturn(Collections.singletonList(session(OTHER_PROJECT)));
            assertRefused();
        }
    }

    @Test
    void aStudyIsNotRetrievedIfThePrearchiveCannotBeChecked() throws Exception {
        routedTo(OTHER_PROJECT);

        try (MockedStatic<PrearcDatabase> prearchive = mockStatic(PrearcDatabase.class)) {
            prearchive.when(() -> PrearcDatabase.getSessionByUID(STUDY_UID)).thenThrow(new SQLException("no connection"));
            assertThatThrownBy(this::importStudy).isInstanceOf(DqrException.class).hasMessageContaining("prearchive");
        }

        verifyNoInteractions(pacsClientService);
        verify(studyRoutingService, never()).close(any());
    }

    private void routedTo(final String project) {
        final StudyRouting routing = new StudyRouting(STUDY_UID, project, null, null, OTHER_USERNAME);
        routing.setCreated(new Date());
        when(studyRoutingService.getStudyRouting(STUDY_UID)).thenReturn(routing);
        when(executedPacsRequestService.wasExecuting(STUDY_UID, project, OTHER_USERNAME, routing.getCreated())).thenReturn(true);
    }

    private static SessionData session(final String project) {
        final SessionData session = new SessionData();
        session.setProject(project);
        return session;
    }

    private void importStudy() throws DqrException {
        final ExecutedPacsRequest request = ExecutedPacsRequest.builder()
                .pacsId(1L).username(USERNAME).xnatProject(PROJECT).studyInstanceUid(STUDY_UID)
                .seriesIds(Collections.emptyList()).destinationAeTitle(AE_TITLE).build();
        request.setRetrieveLevel(RetrieveLevel.STUDY);
        service.importFromPacsRequest(request, user);
    }

    private void verifyRetrieved() throws DqrException {
        verify(pacsClientService).importStudy(any(), eq(user), any(Study.class), eq(AE_TITLE));
    }

    private void assertRefused() {
        // The user may not have access to the other project, so the message must not name it
        assertThatThrownBy(this::importStudy)
                .isInstanceOf(StudyRoutedToOtherProjectException.class)
                .hasMessageContaining(PROJECT)
                .hasMessageNotContaining(OTHER_PROJECT);

        verifyNoInteractions(pacsClientService);
        verify(studyRoutingService, never()).close(any());
    }
}
