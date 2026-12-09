package com.speedbet.api.config;

import io.netty.channel.ChannelOption;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;

@Configuration
public class WebClientConfig {

    /**
     * v254: every provider call used to build a fresh client on the bare
     * default builder — a new connection (DNS + TLS handshake) per call,
     * and no connect timeout at all, so a hung TCP connect could block a
     * deposit thread until the OS gave up. One shared pooled provider for
     * the whole app: connections to the same provider host are reused
     * across calls, and a connect that cannot be made fails fast (5s).
     * No response timeout is set here on purpose — each caller already
     * bounds its own call with a Mono timeout (30s init / 5s verify), and
     * a second, shorter default here would silently change those.
     * Every controller already calls webClientBuilder.build(), so they all
     * pick this up with no other change.
     */
    @Bean
    public WebClient.Builder webClientBuilder() {
        var provider = ConnectionProvider.builder("speedbet-pool")
                .maxConnections(50)
                .pendingAcquireTimeout(Duration.ofSeconds(10))
                .maxIdleTime(Duration.ofSeconds(30))
                .build();
        var httpClient = HttpClient.create(provider)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5000);
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient));
    }
}
