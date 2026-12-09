package com.loadtest.platform.kubernetes;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class KubernetesDeploymentScaler {

    private final ObjectMapper objectMapper;
    private final String kubeconfig;
    private final String context;

    public KubernetesDeploymentScaler(
            ObjectMapper objectMapper,
            @Value("${loadtest.kubernetes.kubeconfig:}") String kubeconfig,
            @Value("${loadtest.kubernetes.context:}") String context
    ) {
        this.objectMapper = objectMapper;
        this.kubeconfig = kubeconfig;
        this.context = context;
    }

    public void scale(DeploymentScale target) {
        runKubectl(target, "scale", "--replicas=" + target.replicas().intValueExact());
    }

    public boolean isReady(DeploymentScale target) {
        JsonNode deployment;
        try {
            deployment = objectMapper.readTree(runKubectl(target, "get", "--output=json"));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法读取 Deployment " + target.namespace() + "/" + target.name() + " 的状态。", exception);
        }
        int replicas = target.replicas().intValueExact();
        if (deployment.path("spec").path("replicas").asInt(-1) != replicas) {
            throw new IllegalStateException(
                    "Deployment " + target.namespace() + "/" + target.name() + " 的目标副本数已变更，预期为 " + replicas + "。"
            );
        }

        JsonNode status = deployment.path("status");
        long generation = deployment.path("metadata").path("generation").asLong(-1);
        return generation >= 0 && status.path("observedGeneration").asLong(-1) >= generation
                && status.path("replicas").asInt() == replicas
                && status.path("updatedReplicas").asInt() == replicas
                && status.path("availableReplicas").asInt() == replicas;
    }

    String runKubectl(DeploymentScale target, String action, String option) {
        if (kubeconfig.isBlank()) {
            throw new IllegalStateException("请在后端配置 LOADTEST_KUBERNETES_KUBECONFIG 后再调整 Deployment 副本数。");
        }
        List<String> command = new ArrayList<>(List.of(
                "kubectl", "--kubeconfig=" + kubeconfig, "--namespace=" + target.namespace(), "--request-timeout=5s"
        ));
        if (!context.isBlank()) {
            command.add("--context=" + context);
        }
        command.addAll(List.of(action, "deployment.apps/" + target.name(), option));

        Process process;
        try {
            process = new ProcessBuilder(command).start();
        } catch (IOException exception) {
            throw new IllegalStateException("无法启动 kubectl，请检查后端服务的 PATH。", exception);
        }

        String targetName = target.namespace() + "/" + target.name();
        FutureTask<String> stdout = readOutput(process.getInputStream());
        FutureTask<String> stderr = readOutput(process.getErrorStream());
        try {
            process.getOutputStream().close();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("访问 Deployment " + targetName + " 超时。");
            }
            if (process.exitValue() != 0) {
                String reason = stderr.get(1, TimeUnit.SECONDS).strip();
                if (reason.isEmpty()) {
                    reason = "退出码 " + process.exitValue();
                }
                throw new IllegalStateException("kubectl " + action + " " + targetName + " 失败。"
                        + reason.substring(0, Math.min(500, reason.length())));
            }
            return stdout.get(1, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("访问 Deployment " + targetName + " 时被中断。", exception);
        } catch (IOException | ExecutionException | TimeoutException exception) {
            throw new IllegalStateException("无法读取 Deployment " + targetName + " 的 kubectl 输出。", exception);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private FutureTask<String> readOutput(InputStream input) {
        FutureTask<String> output = new FutureTask<>(() -> {
            try (input) {
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
        });
        Thread reader = new Thread(output, "kubectl-output");
        reader.setDaemon(true);
        reader.start();
        return output;
    }
}
