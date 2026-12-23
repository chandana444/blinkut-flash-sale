package com.blinkut.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import com.blinkut.traffic.RejectionMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;

class CustomerAdmissionTest {
    @RequireAuthentication(RequireAuthentication.Mode.CUSTOMER)
    static class CustomerEndpoint {
        public void handle() {}
    }

    private final TokenService tokens = mock(TokenService.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final RejectionMetrics rejections = new RejectionMetrics(registry, "inventory");
    private final RequestAuthentication authentication = new RequestAuthentication(tokens, "service", "", 2, 0, rejections);
    private final HandlerMethod handler;

    CustomerAdmissionTest() throws Exception {
        handler = new HandlerMethod(new CustomerEndpoint(), CustomerEndpoint.class.getMethod("handle"));
    }

    private MockHttpServletRequest request(String token) {
        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        return request;
    }

    @Test
    void limitsDatabaseWorkBeforeLookingUpTokensAndReleasesSlots() throws Exception {
        when(tokens.findUser("valid")).thenReturn("user");
        var first = request("valid");
        var second = request("valid");
        var third = request("valid");
        var response = new MockHttpServletResponse();

        assertThat(authentication.preHandle(first, response, handler)).isTrue();
        assertThat(authentication.preHandle(second, response, handler)).isTrue();
        assertThat(authentication.preHandle(third, response, handler)).isFalse();
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("1");
        assertThat(registry.get("blinkut.traffic.rejections")
            .tag("reason", "database_admission").counter().count()).isEqualTo(1);
        verify(tokens, times(2)).findUser("valid");

        authentication.afterCompletion(first, response, handler, null);
        assertThat(authentication.preHandle(third, new MockHttpServletResponse(), handler)).isTrue();
        authentication.afterCompletion(second, response, handler, null);
        authentication.afterCompletion(third, response, handler, null);
    }

    @Test
    void failedAuthenticationAndDatabaseErrorsReleaseSlots() throws Exception {
        when(tokens.findUser("broken")).thenThrow(new IllegalStateException("database unavailable"));
        when(tokens.findUser("valid")).thenReturn("user");
        for (int i = 0; i < 3; i++) {
            var response = new MockHttpServletResponse();
            assertThat(authentication.preHandle(request("invalid"), response, handler)).isFalse();
            assertThat(response.getStatus()).isEqualTo(401);
            assertThatThrownBy(() -> authentication.preHandle(request("broken"), response, handler))
                .isInstanceOf(IllegalStateException.class);
        }
        var valid = request("valid");
        assertThat(authentication.preHandle(valid, new MockHttpServletResponse(), handler)).isTrue();
        authentication.afterCompletion(valid, new MockHttpServletResponse(), handler, null);
    }

    @Test
    void waitingRequestCanEnterWhenSlotIsReleased() throws Exception {
        when(tokens.findUser("valid")).thenReturn("user");
        var admission = new RequestAuthentication(tokens, "service", "", 1, 2000, rejections);
        var first = request("valid");
        var second = request("valid");
        var response = new MockHttpServletResponse();
        assertThat(admission.preHandle(first, response, handler)).isTrue();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var waiting = executor.submit(() -> admission.preHandle(second, new MockHttpServletResponse(), handler));
            assertThatThrownBy(() -> waiting.get(50, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            admission.afterCompletion(first, response, handler, null);
            assertThat(waiting.get(3, TimeUnit.SECONDS)).isTrue();
            admission.afterCompletion(second, response, handler, null);
        } finally {
            executor.shutdownNow();
        }
    }

}
