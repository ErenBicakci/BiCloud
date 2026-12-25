package com.bic.cloud.controlplane.controller;

import com.bic.cloud.controlplane.model.BicloudUser;
import com.bic.cloud.controlplane.model.ProjectImage;
import com.bic.cloud.controlplane.model.UserProject;
import com.bic.cloud.controlplane.repository.ContainerInstanceRepository;
import com.bic.cloud.controlplane.repository.ProjectImageRepository;
import com.bic.cloud.controlplane.repository.UserProjectRepository;
import com.bic.cloud.controlplane.security.BicloudUserDetails;
import com.bic.cloud.controlplane.service.AuditService;
import com.bic.cloud.controlplane.service.DeploymentService;
import com.bic.cloud.controlplane.service.GatewayNotificationService;
import com.bic.cloud.controlplane.service.OrchestrationService;
import com.bic.cloud.controlplane.service.ProjectImageService;
import com.bic.cloud.controlplane.service.ProjectService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Clearing the failure counter is not enough after a crash loop: the crashed
 * replicas are still inside the detection window, so the next self-healing
 * round would put the service straight back into cooldown without a new try.
 */
@ExtendWith(MockitoExtension.class)
class ResetCooldownTest {

    @Mock private ProjectService projectService;
    @Mock private ProjectImageRepository projectImageRepository;
    @Mock private ContainerInstanceRepository containerInstanceRepository;
    @Mock private UserProjectRepository userProjectRepository;
    @Mock private DeploymentService deploymentService;
    @Mock private AuditService auditService;
    @Mock private TransactionTemplate transactionTemplate;
    @Mock private GatewayNotificationService gatewayNotificationService;

    @Test
    @DisplayName("resetting the cooldown clears the failures and retries the deploy immediately")
    void resetRetriesTheDeploy() {
        ProjectImage image = ProjectImage.builder()
                .id(7L)
                .project(new UserProject())
                .serviceName("web")
                .consecutiveDeployFailures(5)
                .lastDeployFailureAt(Instant.now())
                .build();
        when(projectImageRepository.findByIdWithProject(7L)).thenReturn(Optional.of(image));

        controller().resetDeployFailures(7L, new BicloudUserDetails(
                BicloudUser.builder().id(UUID.randomUUID()).username("owner").role("USER").build()));

        assertThat(image.getConsecutiveDeployFailures()).isZero();
        assertThat(image.getLastDeployFailureAt()).isNull();
        verify(deploymentService).deployAsync(7L);
    }

    private ProjectController controller() {
        ProjectImageService projectImageService = new ProjectImageService(
                userProjectRepository, projectImageRepository, projectService, auditService);
        OrchestrationService orchestrationService = new OrchestrationService(
                projectService, projectImageService, projectImageRepository, containerInstanceRepository,
                userProjectRepository, deploymentService, auditService, transactionTemplate,
                gatewayNotificationService);
        return new ProjectController(projectService, projectImageService, orchestrationService);
    }
}
