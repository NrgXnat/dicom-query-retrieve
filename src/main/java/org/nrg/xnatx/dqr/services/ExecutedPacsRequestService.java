/*
 * dicom-query-retrieve: org.nrg.xnatx.dqr.services.ExecutedPacsRequestService
 * XNAT http://www.xnat.org
 * Copyright (c) 2005-2020, Washington University School of Medicine
 * All Rights Reserved
 *
 * Released under the Simplified BSD.
 */

package org.nrg.xnatx.dqr.services;

import org.nrg.xnatx.dqr.domain.entities.ExecutedPacsRequest;

import java.util.Date;

/**
 * Created by mike on 1/19/18.
 */
public interface ExecutedPacsRequestService extends BasePacsRequestService<ExecutedPacsRequest> {
    String TYPE = "executed";

    ExecutedPacsRequest getMostRecentForRequestIdAndStudyInstanceUid(String requestId, String studyInstanceUid);

    /**
     * Indicates whether a user's request to import a study into a project was being executed at the given time.
     */
    boolean wasExecuting(String studyInstanceUid, String projectId, String username, Date time);
}
