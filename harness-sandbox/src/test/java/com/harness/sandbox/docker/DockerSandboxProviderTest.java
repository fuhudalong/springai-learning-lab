package com.harness.sandbox.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import com.harness.core.model.sandbox.ExecuteResult;
import com.harness.sandbox.config.SandboxProperties;
import com.harness.sandbox.workspace.WorkspacePathGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 基于 Mock DockerClient 验证 docker-java 沙盒懒创建、同会话复用、退出码回传与容器销毁逻辑（无需本机启动 Docker Desktop）。
 */
class DockerSandboxProviderTest {

    @TempDir
    Path tempDir;

    @Test
    void resolvesDefaultDockerHostByOperatingSystem() {
        assertEquals("tcp://10.0.0.1:2375", DockerClientFactory.resolveDockerHost("tcp://10.0.0.1:2375", "", "Windows 11"));
        assertEquals("unix:///custom.sock", DockerClientFactory.resolveDockerHost("", "unix:///custom.sock", "Windows 11"));
        assertEquals(DockerClientFactory.WINDOWS_DEFAULT_DOCKER_HOST, DockerClientFactory.resolveDockerHost("", "", "Windows 11"));
        assertEquals(DockerClientFactory.UNIX_DEFAULT_DOCKER_HOST, DockerClientFactory.resolveDockerHost("", "", "Linux"));
    }

    @Test
    void lazyCreatesContainerThenReusesAcrossCommandsAndDropsCleanly() {
        SandboxProperties props = new SandboxProperties();
        props.setWorkspaceRoot(tempDir.toString());
        props.getDocker().setImage("python:3.12-slim");
        props.getDocker().setNetworkMode("bridge");

        WorkspacePathGuard guard = new WorkspacePathGuard(tempDir);
        DockerClient docker = mock(DockerClient.class);

        String containerName = WorkspacePathGuard.containerNameForSession("sess-docker");

        // 首次 inspect 按容器名抛 NotFound，触发新建；后续按 containerId inspect 返回 running=true
        InspectContainerCmd inspectByName = mock(InspectContainerCmd.class);
        when(inspectByName.exec()).thenThrow(new NotFoundException("not found"));
        when(docker.inspectContainerCmd(containerName)).thenReturn(inspectByName);

        InspectContainerResponse runningResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState runningState = mock(InspectContainerResponse.ContainerState.class);
        when(runningState.getRunning()).thenReturn(true);
        when(runningResp.getState()).thenReturn(runningState);
        InspectContainerCmd inspectById = mock(InspectContainerCmd.class);
        when(inspectById.exec()).thenReturn(runningResp);
        when(docker.inspectContainerCmd("cid-1234567890ab")).thenReturn(inspectById);

        CreateContainerCmd createCmd = mock(CreateContainerCmd.class);
        CreateContainerResponse createResp = new CreateContainerResponse();
        createResp.setId("cid-1234567890ab");
        when(docker.createContainerCmd("python:3.12-slim")).thenReturn(createCmd);
        when(createCmd.withName(anyString())).thenReturn(createCmd);
        when(createCmd.withWorkingDir(anyString())).thenReturn(createCmd);
        when(createCmd.withCmd(any(String[].class))).thenReturn(createCmd);
        when(createCmd.withLabels(anyMap())).thenReturn(createCmd);
        when(createCmd.withHostConfig(any())).thenReturn(createCmd);
        when(createCmd.exec()).thenReturn(createResp);

        StartContainerCmd startCmd = mock(StartContainerCmd.class);
        when(docker.startContainerCmd("cid-1234567890ab")).thenReturn(startCmd);

        ExecCreateCmd execCreateCmd = mock(ExecCreateCmd.class);
        ExecCreateCmdResponse execCreateResp = mock(ExecCreateCmdResponse.class);
        when(execCreateResp.getId()).thenReturn("exec-01");
        when(docker.execCreateCmd("cid-1234567890ab")).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStdout(anyBoolean())).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStderr(anyBoolean())).thenReturn(execCreateCmd);
        when(execCreateCmd.withWorkingDir(anyString())).thenReturn(execCreateCmd);
        when(execCreateCmd.withEnv(anyList())).thenReturn(execCreateCmd);
        when(execCreateCmd.withCmd(any(String[].class))).thenReturn(execCreateCmd);
        when(execCreateCmd.exec()).thenReturn(execCreateResp);

        ExecStartCmd execStartCmd = mock(ExecStartCmd.class);
        when(docker.execStartCmd("exec-01")).thenReturn(execStartCmd);
        when(execStartCmd.exec(any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            ResultCallback<Frame> cb = (ResultCallback<Frame>) inv.getArgument(0);
            cb.onNext(new Frame(StreamType.STDOUT, "hello from sandbox\n".getBytes(StandardCharsets.UTF_8)));
            cb.onComplete();
            return cb;
        });

        InspectExecCmd inspectExecCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectExecResp = mock(InspectExecResponse.class);
        when(inspectExecResp.getExitCodeLong()).thenReturn(0L);
        when(docker.inspectExecCmd("exec-01")).thenReturn(inspectExecCmd);
        when(inspectExecCmd.exec()).thenReturn(inspectExecResp);

        RemoveContainerCmd removeCmd = mock(RemoveContainerCmd.class);
        when(docker.removeContainerCmd("cid-1234567890ab")).thenReturn(removeCmd);
        when(removeCmd.withForce(true)).thenReturn(removeCmd);
        when(removeCmd.withRemoveVolumes(true)).thenReturn(removeCmd);

        DockerSandboxProvider provider = new DockerSandboxProvider(props, guard, docker);

        // 连续执行 2 次命令：容器只应创建 1 次，exec 应执行 2 次
        ExecuteResult r1 = provider.execute("sess-docker", "echo hi", ".", Duration.ofSeconds(10), Map.of("A", "1"));
        ExecuteResult r2 = provider.execute("sess-docker", "pwd", ".", Duration.ofSeconds(10), Map.of());

        assertTrue(r1.isSuccess());
        assertEquals("hello from sandbox\n", r1.output());
        assertEquals(0, r2.exitCode());
        assertFalse(r2.timedOut());
        assertEquals(1, provider.activeContainerCount());

        verify(docker, times(1)).createContainerCmd("python:3.12-slim");
        verify(docker, times(2)).execCreateCmd("cid-1234567890ab");

        provider.dropSession("sess-docker");
        assertEquals(0, provider.activeContainerCount());
        verify(removeCmd, times(1)).exec();
    }
}
