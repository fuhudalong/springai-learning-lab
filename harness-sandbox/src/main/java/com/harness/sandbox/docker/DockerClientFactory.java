package com.harness.sandbox.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import com.github.dockerjava.transport.DockerHttpClient;
import com.harness.sandbox.config.SandboxProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Locale;

/**
 * 基于官方 {@code docker-java} + Apache HttpClient 5 传输层的客户端构造器。
 *
 * <p>自动兼容不同操作系统本机 Docker 通道：</p>
 * <ul>
 *   <li>优先读取配置 {@code harness.sandbox.docker.host} 或环境变量 {@code DOCKER_HOST}；</li>
 *   <li>Windows 默认使用 Docker Desktop Named Pipe：{@code npipe:////./pipe/docker_engine}；</li>
 *   <li>Linux / macOS 默认使用 Unix Domain Socket：{@code unix:///var/run/docker.sock}。</li>
 * </ul>
 */
@Component
public class DockerClientFactory {

    private static final Logger log = LoggerFactory.getLogger(DockerClientFactory.class);

    public static final String WINDOWS_DEFAULT_DOCKER_HOST = "npipe:////./pipe/docker_engine";
    public static final String UNIX_DEFAULT_DOCKER_HOST = "unix:///var/run/docker.sock";

    public DockerClient create(SandboxProperties properties) {
        String configuredHost = properties.getDocker().getHost();
        String dockerHost = resolveDockerHost(configuredHost, System.getenv("DOCKER_HOST"), System.getProperty("os.name", ""));

        DockerClientConfig config = DefaultDockerClientConfig.createDefaultConfigBuilder()
                .withDockerHost(dockerHost)
                .build();

        DockerHttpClient httpClient = new ApacheDockerHttpClient.Builder()
                .dockerHost(config.getDockerHost())
                .sslConfig(config.getSSLConfig())
                .maxConnections(64)
                .connectionTimeout(Duration.ofSeconds(10))
                .responseTimeout(Duration.ofSeconds(Math.max(180, properties.getCommandTimeoutSeconds() + 30)))
                .build();

        log.info("[Sandbox] 初始化 docker-java 客户端 host={} image={} network={}",
                dockerHost, properties.getDocker().getImage(), properties.getDocker().getNetworkMode());
        return DockerClientImpl.getInstance(config, httpClient);
    }

    static String resolveDockerHost(String configuredHost, String envDockerHost, String osName) {
        if (configuredHost != null && !configuredHost.isBlank()) {
            return configuredHost.trim();
        }
        if (envDockerHost != null && !envDockerHost.isBlank()) {
            return envDockerHost.trim();
        }
        if (osName != null && osName.toLowerCase(Locale.ROOT).contains("win")) {
            return WINDOWS_DEFAULT_DOCKER_HOST;
        }
        return UNIX_DEFAULT_DOCKER_HOST;
    }
}
