/*
 * Copyright 2019 LINE Corporation
 *
 * LINE Corporation licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package com.linecorp.armeria.server;

import java.util.EnumSet;
import java.util.stream.Collectors;

import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.ExchangeType;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.ResponseHeaders;

/**
 * Handles the {@link HttpRequest}s that are not matched by any user-specified {@link Route}s.
 */
final class FallbackService implements HttpService {

    static final FallbackService INSTANCE = new FallbackService();

    private FallbackService() {}

    @Override
    public HttpResponse serve(ServiceRequestContext ctx, HttpRequest req) throws Exception {
        final RoutingContext routingCtx = ctx.routingContext();

        if (routingCtx.status() == RoutingStatus.CORS_PREFLIGHT) {
            // '403 Forbidden' is better for a CORS preflight request than other statuses.
            return newFallbackResponse(ctx, HttpStatus.FORBIDDEN);
        }

        final HttpStatusException cause = routingCtx.deferredStatusException();
        if (cause == null || cause.httpStatus() == HttpStatus.NOT_FOUND) {
            return handleNotFound(ctx, routingCtx);
        }
        final HttpStatus status = cause.httpStatus();
        if (status == HttpStatus.METHOD_NOT_ALLOWED) {
            // RFC 9110, 15.5.6 requires an origin server to generate an 'Allow' header field in a
            // '405 Method Not Allowed' response, containing the methods currently supported by the
            // target resource.
            // https://datatracker.ietf.org/doc/html/rfc9110#name-405-method-not-allowed
            maybeAddAllowHeader(ctx, routingCtx);
        }
        return newFallbackResponse(ctx, status);
    }

    /**
     * Adds an {@code Allow} response header listing the {@link HttpMethod}s supported by the target path,
     * as required for a {@code 405 Method Not Allowed} response by
     * <a href="https://datatracker.ietf.org/doc/html/rfc9110#name-405-method-not-allowed">RFC 9110</a>.
     * The supported methods are discovered by probing the {@link Router} of the {@link VirtualHost} with
     * each known {@link HttpMethod} for the requested path.
     */
    private static void maybeAddAllowHeader(ServiceRequestContext ctx, RoutingContext routingCtx) {
        final VirtualHost virtualHost = routingCtx.virtualHost();
        final HttpMethod requestMethod = routingCtx.method();
        final EnumSet<HttpMethod> allowedMethods = EnumSet.noneOf(HttpMethod.class);
        for (HttpMethod method : HttpMethod.knownMethods()) {
            // The request method returned 405, so it is definitely not allowed. Skip it.
            if (method == requestMethod) {
                continue;
            }
            // Probe the router with the same request but a different method. The probing context suppresses
            // any mutation of the original routing context, so this lookup has no side effects.
            final RoutingContext probingCtx = new MethodProbingRoutingContext(routingCtx.withMethod(method));
            if (virtualHost.findServiceConfig(probingCtx, false).isPresent()) {
                allowedMethods.add(method);
            }
        }
        if (allowedMethods.isEmpty()) {
            return;
        }
        // EnumSet iterates in the natural order of HttpMethod, so the header value is deterministic.
        ctx.addAdditionalResponseHeader(
                HttpHeaderNames.ALLOW,
                allowedMethods.stream().map(HttpMethod::name).collect(Collectors.joining(", ")));
    }

    @Override
    public ExchangeType exchangeType(RoutingContext routingContext) {
        // Send an aggregated response as a workaround for the following issue:
        // 1) `FallbackService` returns a response and then the only headers are written to the channel.
        // 2) The client continues to send a payload that exceeds the maximum length.
        // 3) `Http{1,2}RequestDecoder` tries to fail the request with a 413 Request Entity Too Large response.
        // 4) As the headers have already been written at 1), `fail()` resets the connection.
        // 5) A 413 status or a 404 status is expected but the client ends up with a `ClosedSessionException`.
        return ExchangeType.REQUEST_STREAMING;
    }

    private static HttpResponse handleNotFound(ServiceRequestContext ctx, RoutingContext routingCtx) {
        // Handle 404 Not Found.
        final String oldPath = routingCtx.path();
        if (oldPath.charAt(oldPath.length() - 1) == '/') {
            // No need to send a redirect response because the request path already ends with '/'.
            return newFallbackResponse(ctx, HttpStatus.NOT_FOUND);
        }

        // Handle the case where '/path' (or '/path?query') doesn't exist
        // but '/path/' (or '/path/?query') exists.
        if (!ctx.config().virtualHost().findServiceConfig(routingCtx.withPath(oldPath + '/')).isPresent()) {
            // No need to send a redirect response because '/path/' (or '/path/?query') does not exist.
            return newFallbackResponse(ctx, HttpStatus.NOT_FOUND);
        }

        // Use relative path to handle the case where the server is behind a reverse proxy.
        // The reverse proxy might rewrite the path, so we should use the relative path.
        // For example, if the proxy rewrite the path /proxy/path -> /path, then we should send the location
        // with path/ so that the client can send the request to /proxy/path/ again.
        final int index = oldPath.lastIndexOf('/');
        assert index >= 0;
        String location = oldPath.substring(index + 1) + '/';
        if (routingCtx.query() != null) {
            location += '?' + routingCtx.query();
        }

        return HttpResponse.of(ResponseHeaders.builder(HttpStatus.TEMPORARY_REDIRECT)
                                              .add(HttpHeaderNames.LOCATION, location)
                                              .build());
    }

    private static HttpResponse newFallbackResponse(ServiceRequestContext ctx, HttpStatus status) {
        final ServiceErrorHandler errorHandler = ctx.config().errorHandler();
        final AggregatedHttpResponse rendered = errorHandler.renderStatus(ctx,
                                                                          ctx.request().headers(),
                                                                          status,
                                                                          null,
                                                                          null);
        if (rendered != null) {
            return rendered.toHttpResponse();
        }
        return HttpResponse.of(ResponseHeaders.builder(status)
                                              .endOfStream(true)
                                              .build());
    }

    /**
     * A {@link RoutingContext} that suppresses any mutation of its delegate so that probing which methods
     * a path supports is free of side effects. It is expected to wrap a context whose {@link HttpMethod}
     * has already been overridden via {@link RoutingContext#withMethod(HttpMethod)}.
     */
    private static final class MethodProbingRoutingContext extends RoutingContextWrapper {

        MethodProbingRoutingContext(RoutingContext delegate) {
            super(delegate);
        }

        @Override
        public void deferStatusException(HttpStatusException cause) {
            // No-op: probing must not overwrite the deferred status of the original routing context.
        }

        @Override
        public boolean hasResult() {
            // Pretend a result is already set so that a probing lookup does not set one on the delegate.
            return true;
        }

        @Override
        public void setResult(Routed<ServiceConfig> result) {
            // No-op: probing must not set a result on the original routing context.
        }
    }
}
