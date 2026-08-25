/*
 * Copyright 2026 LINE Corporation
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

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.annotation.Get;
import com.linecorp.armeria.server.annotation.Post;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

/**
 * Verifies that a {@code 405 Method Not Allowed} response carries an {@code Allow} header listing the
 * methods supported by the target path, as required by
 * <a href="https://datatracker.ietf.org/doc/html/rfc9110#name-405-method-not-allowed">RFC 9110, 15.5.6</a>.
 */
class MethodNotAllowedAllowHeaderTest {

    @RegisterExtension
    static final ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) throws Exception {
            // A single service bound to GET and POST on the same path.
            sb.route()
              .path("/foo")
              .methods(HttpMethod.GET, HttpMethod.POST)
              .build((ctx, req) -> HttpResponse.of(HttpStatus.OK));

            // Two separate services bound to different methods on the same path.
            sb.route()
              .path("/bar")
              .methods(HttpMethod.GET)
              .build((ctx, req) -> HttpResponse.of(HttpStatus.OK));
            sb.route()
              .path("/bar")
              .methods(HttpMethod.DELETE)
              .build((ctx, req) -> HttpResponse.of(HttpStatus.OK));

            // An annotated service, which is the primary case the maintainers asked to support.
            sb.annotatedService("/rest", new Object() {
                @Get("/item")
                public HttpResponse get() {
                    return HttpResponse.of(HttpStatus.OK);
                }

                @Post("/item")
                public HttpResponse post() {
                    return HttpResponse.of(HttpStatus.OK);
                }
            });
        }
    };

    @Test
    void allowHeaderListsSupportedMethodsForMultiMethodRoute() {
        final WebClient client = WebClient.of(server.httpUri());
        final AggregatedHttpResponse res =
                client.execute(HttpRequest.of(HttpMethod.DELETE, "/foo")).aggregate().join();
        assertThat(res.status()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        // GET implies HEAD in Armeria, so HEAD is also advertised.
        assertThat(parseAllow(res)).containsExactlyInAnyOrder("GET", "HEAD", "POST");
    }

    @Test
    void allowHeaderAggregatesMethodsAcrossRoutesOnSamePath() {
        final WebClient client = WebClient.of(server.httpUri());
        final AggregatedHttpResponse res =
                client.execute(HttpRequest.of(HttpMethod.PUT, "/bar")).aggregate().join();
        assertThat(res.status()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        assertThat(parseAllow(res)).containsExactlyInAnyOrder("GET", "HEAD", "DELETE");
    }

    @Test
    void allowHeaderIsSetForAnnotatedService() {
        final WebClient client = WebClient.of(server.httpUri());
        final AggregatedHttpResponse res =
                client.execute(HttpRequest.of(HttpMethod.DELETE, "/rest/item")).aggregate().join();
        assertThat(res.status()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        assertThat(parseAllow(res)).containsExactlyInAnyOrder("GET", "HEAD", "POST");
    }

    @Test
    void allowHeaderDoesNotIncludeTheRejectedMethod() {
        final WebClient client = WebClient.of(server.httpUri());
        final AggregatedHttpResponse res =
                client.execute(HttpRequest.of(HttpMethod.DELETE, "/foo")).aggregate().join();
        assertThat(res.status()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        assertThat(parseAllow(res)).doesNotContain("DELETE", "PUT", "PATCH", "OPTIONS");
    }

    private static String[] parseAllow(AggregatedHttpResponse res) {
        final String allow = res.headers().get(HttpHeaderNames.ALLOW);
        assertThat(allow).isNotNull();
        return allow.split(",\\s*");
    }
}
