package com.bic.cloud.worker.scheduler;

import com.bic.cloud.worker.client.ControlPlaneHttpClient;
import com.bic.cloud.worker.config.WorkerStartup;
import com.bic.cloud.worker.docker.DockerContainerService;
import com.github.dockerjava.api.model.Container;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ContainerHealthSchedulerTest {

    private static final String STATUS_URL = "http://control-plane:8080/api/workers/container-status";

    private MockRestServiceServer controlPlane;
    private ContainerHealthScheduler scheduler;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        controlPlane = MockRestServiceServer.bindTo(builder).build();

        ControlPlaneHttpClient client = new ControlPlaneHttpClient(builder.build());
        ReflectionTestUtils.setField(client, "controlPlaneUrl", "http://control-plane:8080");
        ReflectionTestUtils.setField(client, "apiKey", "test-api-key");

        WorkerStartup workerStartup = mock(WorkerStartup.class);
        when(workerStartup.isRegistered()).thenReturn(true);
        when(workerStartup.getWorkerId()).thenReturn(UUID.randomUUID());

        Container exited = mock(Container.class);
        when(exited.getId()).thenReturn("exited-1");
        when(exited.getState()).thenReturn("exited");
        DockerContainerService docker = mock(DockerContainerService.class);
        when(docker.listManagedContainers()).thenReturn(List.of(exited));

        scheduler = new ContainerHealthScheduler(docker, client, workerStartup);
    }

    @Test
    @DisplayName("an exit report the control plane did not receive is sent again, then only once")
    void undeliveredExitReportIsRetried() {
        controlPlane.expect(once(), requestTo(STATUS_URL)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        controlPlane.expect(once(), requestTo(STATUS_URL)).andRespond(withSuccess("", MediaType.APPLICATION_JSON));

        scheduler.checkContainersHealth();
        scheduler.checkContainersHealth();
        scheduler.checkContainersHealth();

        controlPlane.verify();
    }
}
