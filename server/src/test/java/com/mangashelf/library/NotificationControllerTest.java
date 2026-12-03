package com.mangashelf.library;

import com.mangashelf.config.GlobalExceptionHandler;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.identity.IdentityWebConfig;
import com.mangashelf.identity.SecurityConfig;
import com.mangashelf.identity.TokenAuthentication;
import com.mangashelf.identity.TokenService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class NotificationControllerTest {

    private static final String URL = "/api/v1/me/notifications";
    private static final String TOKEN = TokenService.TOKEN_PREFIX + "notifications-test";
    private static final CurrentUser USER = new CurrentUser(UUID.randomUUID(), "reader", "USER");
    private static final String CSRF_VALUE = "test-csrf-token-value";

    private AnnotationConfigWebApplicationContext context;
    private NotificationRepository repository;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment().setActiveProfiles("api");
        context.register(TestWebConfig.class, SecurityConfig.class, IdentityWebConfig.class,
                NotificationController.class, NotificationService.class, GlobalExceptionHandler.class);
        context.refresh();
        repository = context.getBean(NotificationRepository.class);
        when(context.getBean(TokenService.class).authenticate(TOKEN))
                .thenReturn(new TokenAuthentication(USER, Set.of()));
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean(FilterChainProxy.class)).build();
    }

    @AfterEach
    void closeContext() {
        context.close();
    }

    private MockHttpSession authenticatedSession() {
        MockHttpSession session = new MockHttpSession();
        var auth = new UsernamePasswordAuthenticationToken(
                USER, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(auth));
        return session;
    }

    @Test
    void guestReceives401AndBearerTokenAndMissingCsrfReceive403() throws Exception {
        // 1. 访客访问全部 4 个通知端点均返回 401
        mvc.perform(get(URL)).andExpect(status().isUnauthorized());
        mvc.perform(get(URL + "/unread-count")).andExpect(status().isUnauthorized());
        mvc.perform(post(URL + "/{id}/read", UUID.randomUUID())).andExpect(status().isUnauthorized());
        mvc.perform(post(URL + "/read-all")).andExpect(status().isUnauthorized());

        // 2. 受限 Bearer API Token 不允许读写个人站内通知收件箱（403）
        mvc.perform(get(URL).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isForbidden());
        mvc.perform(get(URL + "/unread-count").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden());
        mvc.perform(post(URL + "/{id}/read", UUID.randomUUID()).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden());
        mvc.perform(post(URL + "/read-all").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden());

        // 3. 浏览器会话写操作缺少 CSRF 凭证返回 403
        MockHttpSession session = authenticatedSession();
        mvc.perform(post(URL + "/read-all").session(session)).andExpect(status().isForbidden());
        mvc.perform(post(URL + "/{id}/read", UUID.randomUUID()).session(session)).andExpect(status().isForbidden());
        verifyNoInteractions(repository);
    }

    @Test
    void listValidatesLimitRangeAndReturnsUnreadCountForSessionUser() throws Exception {
        MockHttpSession session = authenticatedSession();
        when(repository.countUnread(USER.id())).thenReturn(7L);

        mvc.perform(get(URL).session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.unreadCount").value(7));
        mvc.perform(get(URL).param("unreadOnly", "true").param("limit", "100").session(session))
                .andExpect(status().isOk());
        mvc.perform(get(URL + "/unread-count").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.unreadCount").value(7));

        // 显式越界 limit 必须直接返回 400 INVALID_LIMIT，不静默回退
        mvc.perform(get(URL).param("limit", "0").session(session))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_LIMIT"));
        mvc.perform(get(URL).param("limit", "500").session(session))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_LIMIT"));

        verify(repository).listForUser(USER.id(), false, 30);
        verify(repository).listForUser(USER.id(), true, 100);
    }

    @Test
    void sessionUserWithCsrfCanMarkReadAndUnknownReturns404() throws Exception {
        MockHttpSession session = authenticatedSession();
        Cookie xsrf = new Cookie("XSRF-TOKEN", CSRF_VALUE);
        UUID ownId = UUID.randomUUID();
        UUID missingId = UUID.randomUUID();
        when(repository.markRead(USER.id(), ownId)).thenReturn(true);

        mvc.perform(post(URL + "/{id}/read", ownId).session(session)
                        .cookie(xsrf).header("X-XSRF-TOKEN", CSRF_VALUE))
                .andExpect(status().isNoContent());
        mvc.perform(post(URL + "/{id}/read", missingId).session(session)
                        .cookie(xsrf).header("X-XSRF-TOKEN", CSRF_VALUE))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOTIFICATION_NOT_FOUND"));
        verify(repository).markRead(USER.id(), missingId);

        when(repository.markAllRead(USER.id())).thenReturn(2);
        mvc.perform(post(URL + "/read-all").session(session)
                        .cookie(xsrf).header("X-XSRF-TOKEN", CSRF_VALUE))
                .andExpect(status().isOk()).andExpect(jsonPath("$.marked").value(2));
    }

    @EnableWebMvc
    static class TestWebConfig {
        @Bean NotificationRepository notificationRepository() { return mock(NotificationRepository.class); }
        @Bean TokenService tokenService() { return mock(TokenService.class); }
        @Bean UserDetailsService userDetailsService() { return mock(UserDetailsService.class); }
    }
}
