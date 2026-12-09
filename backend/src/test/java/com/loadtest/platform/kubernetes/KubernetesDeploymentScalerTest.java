package com.loadtest.platform.kubernetes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class KubernetesDeploymentScalerTest {

    private final KubernetesDeploymentScaler scaler = spy(new KubernetesDeploymentScaler(new ObjectMapper(), "/config/kubeconfig", ""));

    @Test
    void scalesTheConfiguredDeploymentAndWaitsForTheCurrentGenerationToBeAvailable() {
        DeploymentScale target = new DeploymentScale("test", "customer", BigDecimal.valueOf(8));
        doReturn("").when(scaler).runKubectl(target, "scale", "--replicas=8");
        doReturn(
                deploymentStatus(8, 2, 8, 8, 8),
                deploymentStatus(8, 3, 8, 8, 7),
                deploymentStatus(8, 3, 8, 8, 8)
        ).when(scaler).runKubectl(target, "get", "--output=json");

        scaler.scale(target);

        verify(scaler).runKubectl(target, "scale", "--replicas=8");
        assertThat(scaler.isReady(target)).isFalse();
        assertThat(scaler.isReady(target)).isFalse();
        assertThat(scaler.isReady(target)).isTrue();
    }

    @Test
    void waitsForTheReportedReplicaCountToReachZero() {
        DeploymentScale target = new DeploymentScale("test", "customer", BigDecimal.ZERO);
        doReturn(
                deploymentStatus(0, 3, 1, 0, 0),
                """
                {"metadata":{"generation":3},"spec":{"replicas":0},"status":{"observedGeneration":3}}
                """
        ).when(scaler).runKubectl(target, "get", "--output=json");

        assertThat(scaler.isReady(target)).isFalse();
        assertThat(scaler.isReady(target)).isTrue();
    }

    @Test
    void reportsWhenTheDesiredReplicaCountChangesWhilePreparing() {
        DeploymentScale target = new DeploymentScale("test", "customer", BigDecimal.valueOf(8));
        doReturn(deploymentStatus(4, 3, 4, 4, 4)).when(scaler).runKubectl(target, "get", "--output=json");

        assertThatThrownBy(() -> scaler.isReady(target))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("目标副本数已变更");
    }

    private String deploymentStatus(int desired, int observedGeneration, int replicas, int updated, int available) {
        return """
                {
                  "metadata":{"generation":3},
                  "spec":{"replicas":%d},
                  "status":{"observedGeneration":%d,"replicas":%d,"updatedReplicas":%d,"availableReplicas":%d}
                }
                """.formatted(desired, observedGeneration, replicas, updated, available);
    }
}
