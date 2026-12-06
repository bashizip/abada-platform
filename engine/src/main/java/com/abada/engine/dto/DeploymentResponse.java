package com.abada.engine.dto;

import com.abada.engine.core.versioning.DeploymentSource;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;

/**
 * @param source the Git source recorded on this version (G2); omitted from the JSON when the version was deployed
 *               without one, so a deployment without source fields answers exactly as before.
 */
public record DeploymentResponse(
        String status,
        String processDefinitionId,
        String deploymentId,
        int version,
        String definitionFormatVersion,
        String schemaType,
        List<String> compatibilityProfiles,
        Map<String, Object> compatibilityReport,
        @JsonInclude(JsonInclude.Include.NON_NULL) DeploymentSource source) {

    public DeploymentResponse(String status, String processDefinitionId, String deploymentId, int version,
            String definitionFormatVersion, String schemaType, List<String> compatibilityProfiles,
            Map<String, Object> compatibilityReport) {
        this(status, processDefinitionId, deploymentId, version, definitionFormatVersion, schemaType,
                compatibilityProfiles, compatibilityReport, null);
    }
}
