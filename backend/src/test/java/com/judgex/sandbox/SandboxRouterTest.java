package com.judgex.sandbox;

import com.judgex.config.JudgexProps;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SandboxRouterTest {

    @Test
    void explicitDockerModeKeepsDockerWhenDaemonIsUnavailable() {
        var props = mock(JudgexProps.class);
        when(props.sandbox()).thenReturn(new JudgexProps.Sandbox("docker", 4096, ".", "",
                "", "", 3000, 500));
        var docker = mock(DockerSandbox.class);
        var local = mock(LocalSandbox.class);
        var router = new SandboxRouter(props, docker, local);
        var command = List.of("java", "Main");
        var workDir = Path.of(".");
        var unavailable = ExecResult.systemError("docker daemon unavailable");
        when(docker.exec(command, workDir, "", 1000, 256, 4096)).thenReturn(unavailable);

        assertThat(router.available()).isFalse();
        assertThat(router.exec(command, workDir, "", 1000, 256, 4096)).isSameAs(unavailable);
        verifyNoInteractions(local);
    }
}
