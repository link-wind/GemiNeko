package com.mangashelf;

import com.mangashelf.external.anime.BangumiController;
import com.mangashelf.external.anime.ExternalCatalogController;
import com.mangashelf.external.anime.ExternalPlaybackController;
import com.mangashelf.external.anime.ExternalSourceController;
import com.mangashelf.external.discovery.CatalogRankingController;
import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.OptionalAuthUser;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 契约护栏（Wave 4-B）：精确核验原 ExternalController 的全部 37 条路由在拆分至 5 个
 * 职责单一 Controller 后 100% 保留——含类级注解、HTTP 方法/路径、无重复冲突、鉴权注解级别、
 * 关键改名查询参数（?catalog=...）与 ICS produces 媒体类型。
 */
class ExternalControllerRoutesContractTest {

    private static final Set<String> EXPECTED_AUTH_REQUIRED_ROUTES = new TreeSet<>(Set.of(
            "POST /api/v1/admin/external-sources",
            "POST /api/v1/admin/external-sources/{id}/toggle",
            "DELETE /api/v1/admin/external-sources/{id}",
            "POST /api/v1/works/{workId}/external-search",
            "POST /api/v1/works/{workId}/external-episodes/parse",
            "POST /api/v1/works/{workId}/external-episodes",
            "GET /api/v1/works/{workId}/play-target",
            "GET /api/v1/works/{workId}/external-meta",
            "GET /api/v1/works/{workId}/external-episodes",
            "DELETE /api/v1/external-episodes/{id}",
            "POST /api/v1/danmaku",
            "POST /api/v1/admin/catalog-sync",
            "GET /api/v1/admin/catalog-sync",
            "POST /api/v1/catalog-items/{id}/materialize",
            "POST /api/v1/admin/bangumi-sync",
            "GET /api/v1/admin/bangumi-sync",
            "POST /api/v1/admin/bangumi-enrich",
            "POST /api/v1/admin/anime-hd-enrich",
            "POST /api/v1/admin/catalog-ranking/recompute",
            "POST /api/v1/admin/catalog-ranking/enrich-anime",
            "POST /api/v1/admin/catalog-ranking/enrich-manga"
    ));

    private static final Set<String> EXPECTED_OPTIONAL_OR_PUBLIC_ROUTES = new TreeSet<>(Set.of(
            "GET /api/v1/external-sources",
            "POST /api/v1/external-episodes/{id}/resolve",
            "GET /api/v1/external-episodes/{id}/resolve",
            "GET /api/v1/danmaku",
            "GET /api/v1/catalog-items",
            "GET /api/v1/catalog-items/genres",
            "GET /api/v1/catalog-covers/{itemId}",
            "GET /api/v1/catalog-items/{id}/episodes",
            "POST /api/v1/catalog-items/{id}/extra-lines",
            "GET /api/v1/catalog-items/{id}/play-target",
            "GET /api/v1/catalog-items/{id}",
            "GET /api/v1/bangumi-banners/{subjectId}",
            "GET /api/v1/bangumi-covers/{subjectId}",
            "GET /api/v1/calendar",
            "GET /api/v1/calendar/seasons",
            "GET /api/v1/calendar/ics"
    ));

    @Test
    void splitControllersPreserveAll37RoutesAuthSemanticsAndCriticalParams() {
        List<Class<?>> controllers = List.of(
                ExternalSourceController.class,
                ExternalPlaybackController.class,
                ExternalCatalogController.class,
                BangumiController.class,
                CatalogRankingController.class
        );
        List<String> registered = new ArrayList<>();
        Map<String, Method> routeToMethod = new TreeMap<>();
        Set<String> authRequired = new TreeSet<>();
        Set<String> optionalOrPublic = new TreeSet<>();

        for (Class<?> controller : controllers) {
            assertTrue(AnnotatedElementUtils.hasAnnotation(controller, RestController.class),
                    controller.getSimpleName() + " 必须标注 @RestController");
            assertTrue(AnnotatedElementUtils.hasAnnotation(controller, Validated.class),
                    controller.getSimpleName() + " 必须标注 @Validated");
            Profile profile = AnnotatedElementUtils.findMergedAnnotation(controller, Profile.class);
            if (profile != null) {
                assertFalse(Arrays.asList(profile.value()).contains("worker"),
                        controller.getSimpleName() + " 不得限制为 worker profile");
            }

            RequestMapping typeMapping = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
            String prefix = (typeMapping != null && typeMapping.path().length > 0) ? typeMapping.path()[0] : "";
            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping == null) continue;
                assertTrue(mapping.method().length > 0,
                        controller.getSimpleName() + "." + method.getName() + " 必须显式声明 HTTP 方法");
                assertTrue(mapping.path().length > 0,
                        controller.getSimpleName() + "." + method.getName() + " 必须显式声明路径");
                boolean hasAuthUser = Arrays.stream(method.getParameters())
                        .anyMatch(p -> p.isAnnotationPresent(AuthUser.class));
                boolean hasOptionalAuth = Arrays.stream(method.getParameters())
                        .anyMatch(p -> p.isAnnotationPresent(OptionalAuthUser.class));
                assertFalse(hasAuthUser && hasOptionalAuth,
                        method.getName() + " 不应同时标注 @AuthUser 与 @OptionalAuthUser");
                for (RequestMethod httpMethod : mapping.method()) {
                    for (String path : mapping.path()) {
                        String route = httpMethod.name() + " " + prefix + path;
                        registered.add(route);
                        routeToMethod.put(route, method);
                        if (hasAuthUser) {
                            authRequired.add(route);
                        } else {
                            optionalOrPublic.add(route);
                        }
                    }
                }
            }
        }

        Set<String> expectedAll = new TreeSet<>(EXPECTED_AUTH_REQUIRED_ROUTES);
        expectedAll.addAll(EXPECTED_OPTIONAL_OR_PUBLIC_ROUTES);
        assertEquals(37, expectedAll.size());
        assertEquals(registered.size(), routeToMethod.size(), "检测到重复注册的 HTTP 路由: " + registered);
        assertEquals(expectedAll, routeToMethod.keySet(), "拆分后路由集合与原 ExternalController 不一致");
        assertEquals(EXPECTED_AUTH_REQUIRED_ROUTES, authRequired, "@AuthUser 鉴权路由集合发生变化");
        assertEquals(EXPECTED_OPTIONAL_OR_PUBLIC_ROUTES, optionalOrPublic, "公开/可选鉴权路由集合发生变化");

        // 核验关键改名查询参数：POST /api/v1/admin/anime-hd-enrich 必须接受 ?catalog=... 与 ?banners=...
        Method hdEnrich = routeToMethod.get("POST /api/v1/admin/anime-hd-enrich");
        assertNotNull(hdEnrich);
        Set<String> hdParamNames = new TreeSet<>();
        for (Parameter p : hdEnrich.getParameters()) {
            RequestParam rp = AnnotatedElementUtils.findMergedAnnotation(p, RequestParam.class);
            if (rp != null) {
                hdParamNames.add(rp.name().isEmpty() ? p.getName() : rp.name());
            }
        }
        assertEquals(Set.of("banners", "catalog"), hdParamNames);

        // 核验 ICS 订阅端点媒体类型
        Method icsMethod = routeToMethod.get("GET /api/v1/calendar/ics");
        RequestMapping icsMapping = AnnotatedElementUtils.findMergedAnnotation(icsMethod, RequestMapping.class);
        assertNotNull(icsMapping);
        assertTrue(Arrays.asList(icsMapping.produces()).contains("text/calendar; charset=utf-8"));
    }
}
