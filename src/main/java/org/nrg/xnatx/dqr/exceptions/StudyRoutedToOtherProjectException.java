/*
 * dicom-query-retrieve: org.nrg.xnatx.dqr.exceptions.StudyRoutedToOtherProjectException
 * XNAT http://www.xnat.org
 * Copyright (c) 2005-2026, Washington University School of Medicine
 * All Rights Reserved
 *
 * Released under the Simplified BSD.
 */

package org.nrg.xnatx.dqr.exceptions;

/**
 * Thrown before anything is requested from the PACS when a study can't be imported into a project
 * because XNAT would file its images in another project. The message doesn't name the other project,
 * since the user who made the request may not have access to it.
 */
public class StudyRoutedToOtherProjectException extends DqrException {
    private static final long serialVersionUID = 3157824990361475526L;

    public StudyRoutedToOtherProjectException(final String studyInstanceUid, final String projectId) {
        super("Study " + studyInstanceUid + " was not requested for project " + projectId + " because XNAT is set to file it in another project, which may still be importing it."
              + " Try again once that project's session has been archived or deleted, or ask an administrator to check the routing for this study.");
    }
}
