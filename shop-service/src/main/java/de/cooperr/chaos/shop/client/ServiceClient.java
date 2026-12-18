package de.cooperr.chaos.shop.client;

import de.cooperr.chaos.shop.exception.DownstreamServiceException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.function.Supplier;

/**
 * Base class for clients that call another service of the shop over HTTP.
 * <p>
 * It owns the {@link RestClient} for the target service and translates technical failures
 * (connection errors, error statuses, empty responses) into a {@link DownstreamServiceException},
 * so callers only deal with the shop's own exceptions.
 */
abstract class ServiceClient {

    private static final Logger log = LoggerFactory.getLogger(ServiceClient.class);

    private final String service;

    protected final RestClient restClient;

    private final @Nullable CircuitBreaker circuitBreaker;

    private final @Nullable Retry retry;

    /**
     * Creates a client for one downstream service.
     *
     * @param service the name of the downstream service, used in error messages and logs
     * @param baseUrl the base URL of the downstream service, e.g. {@code http://localhost:8081}
     */
    protected ServiceClient(String service, String baseUrl) {
        this(service, RestClient.builder().baseUrl(baseUrl).build());
    }

    /**
     * Creates a client for one downstream service with a prepared {@link RestClient}, e.g. one bound
     * to a mock server in tests.
     *
     * @param service    the name of the downstream service, used in error messages and logs
     * @param restClient the client to use for all requests to the downstream service
     */
    protected ServiceClient(String service, RestClient restClient) {
        this(service, restClient, null);
    }

    /**
     * Creates a client for one downstream service whose calls are guarded by a circuit breaker.
     *
     * @param service        the name of the downstream service, used in error messages and logs
     * @param restClient     the client to use for all requests to the downstream service
     * @param circuitBreaker the circuit breaker around every call, or {@code null} for unguarded calls
     */
    protected ServiceClient(String service, RestClient restClient, @Nullable CircuitBreaker circuitBreaker) {
        this(service, restClient, circuitBreaker, null);
    }

    /**
     * Creates a client for one downstream service whose calls are guarded by a circuit breaker and
     * repeated by a retry.
     *
     * @param service        the name of the downstream service, used in error messages and logs
     * @param restClient     the client to use for all requests to the downstream service
     * @param circuitBreaker the circuit breaker around every attempt, or {@code null} for none
     * @param retry          the retry around the circuit breaker, or {@code null} for none
     */
    protected ServiceClient(String service, RestClient restClient,
                            @Nullable CircuitBreaker circuitBreaker, @Nullable Retry retry) {
        this.service = service;
        this.restClient = restClient;
        this.circuitBreaker = circuitBreaker;
        this.retry = retry;
    }

    /**
     * Takes the circuit breaker of a service from the registry and logs its state transitions on INFO.
     */
    protected static CircuitBreaker circuitBreaker(CircuitBreakerRegistry registry, String service) {
        CircuitBreaker circuitBreaker = registry.circuitBreaker(service);
        circuitBreaker.getEventPublisher().onStateTransition(event ->
                log.info("Circuit breaker {}: {}", event.getCircuitBreakerName(), event.getStateTransition()));
        return circuitBreaker;
    }

    /**
     * Takes the retry of a service from the registry and logs every repetition on DEBUG.
     */
    protected static Retry retry(RetryRegistry registry, String service) {
        Retry retry = registry.retry(service);
        retry.getEventPublisher().onRetry(event ->
                log.debug("Retry {}: attempt {} failed, waiting {}",
                        event.getName(), event.getNumberOfRetryAttempts(), event.getWaitInterval()));
        return retry;
    }

    /**
     * Executes a request against the downstream service.
     * <p>
     * A {@link RestClientException} (connection error or error status) and an empty response are
     * translated into a {@link DownstreamServiceException}. Other exceptions, such as those thrown by
     * {@code onStatus} handlers, are passed on unchanged.
     * <p>
     * With a circuit breaker, every failure counts towards opening it. While it is open, the request
     * is not sent at all and a {@link DownstreamServiceException} is thrown right away.
     * <p>
     * With a retry, it wraps the circuit breaker (retry outside, breaker inside): every attempt counts in
     * the breaker, and once the breaker is open the first attempt fails with
     * {@link CallNotPermittedException}, which the retry does not repeat.
     *
     * @param request the request to execute, returning the response body
     * @param <T>     the type of the response body
     * @return the response body, never {@code null}
     * @throws DownstreamServiceException if the request fails, the response is empty or the circuit
     *                                    breaker is open
     */
    protected <T> T call(Supplier<T> request) {
        Supplier<T> call = () -> execute(request);
        if (circuitBreaker != null) {
            call = CircuitBreaker.decorateSupplier(circuitBreaker, call);
        }
        if (retry != null) {
            call = Retry.decorateSupplier(retry, call);
        }
        try {
            return call.get();
        } catch (CallNotPermittedException e) {
            throw new DownstreamServiceException(service, e);
        }
    }

    private <T> T execute(Supplier<T> request) {
        try {
            T response = request.get();
            if (response == null) {
                throw new DownstreamServiceException(service, new IllegalStateException("Empty response"));
            }
            return response;
        } catch (RestClientException e) {
            throw new DownstreamServiceException(service, e);
        }
    }
}
