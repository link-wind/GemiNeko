package com.mangashelf;

import com.mangashelf.external.cinema.CinemaController;
import com.mangashelf.external.cinema.CinemaProgressController;
import com.mangashelf.external.cinema.CinemaSourceController;
import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.OptionalAuthUser;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 影视专区路由与鉴权契约护栏：
 * 锁定 CinemaController（16 条公开只读 GET 路由）、CinemaSourceController（9 条管理员鉴权路由）
 * 与 CinemaProgressController（4 条登录态影视进度路由）。
 */
class CinemaControllerRoutesContractTest {

    private static final Set<String> EXPECTED_PUBLIC_ROUTES = new TreeSet<>(Set.of(
            "GET /api/v1/cinema/capabilities",
            "GET /api/v1/cinema/sources",
            "GET /api/v1/cinema/sources/{sourceKey}/categories",
            "GET /api/v1/cinema/sources/{sourceKey}/latest",
            "GET /api/v1/cinema/search",
            "GET /api/v1/cinema/search/stream",
            "GET /api/v1/cinema/sources/{sourceKey}/items/{vodId}",
            "GET /api/v1/cinema/douban/tags",
            "GET /api/v1/cinema/douban/discover",
            "GET /api/v1/cinema/douban-poster",
            "GET /api/v1/cinema/tmdb/genres",
            "GET /api/v1/cinema/tmdb/discover",
            "GET /api/v1/cinema/tmdb/{type}/{tmdbId}",
            "GET /api/v1/cinema/tmdb-poster",
            "GET /api/v1/cinema/hls/playlist",
            "GET /api/v1/cinema/hls/variant"
    ));

    private static final Set<String> EXPECTED_ADMIN_ROUTES = new TreeSet<>(Set.of(
            "GET /api/v1/admin/cinema/sources",
            "POST /api/v1/admin/cinema/sources",
            "PUT /api/v1/admin/cinema/sources/{id}",
            "DELETE /api/v1/admin/cinema/sources/{id}",
            "POST /api/v1/admin/cinema/sources/import-moontv",
            "POST /api/v1/admin/cinema/sources/import-subscription",
            "GET /api/v1/admin/cinema/sources/export-moontv",
            "POST /api/v1/admin/cinema/sources/{id}/check",
            "POST /api/v1/admin/cinema/sources/check-all"
    ));

    private static final Set<String> EXPECTED_PROGRESS_ROUTES = new TreeSet<>(Set.of(
            "PUT /api/v1/me/cinema-progress",
            "GET /api/v1/me/cinema-progress",
            "GET /api/v1/me/cinema-progress/item",
            "DELETE /api/v1/me/cinema-progress/item"
    ));

    @Test
    void cinemaControllersPreserveAll29RoutesAndAuthBoundaries() {
        Set<String> actualPublic = collectRoutes(CinemaController.class, false);
        Set<String> actualAdmin = collectRoutes(CinemaSourceController.class, true);
        Set<String> actualProgress = collectRoutes(CinemaProgressController.class, true);

        assertEquals(EXPECTED_PUBLIC_ROUTES, actualPublic, "CinemaController 公开路由集合不匹配");
        assertEquals(EXPECTED_ADMIN_ROUTES, actualAdmin, "CinemaSourceController 管理员路由集合不匹配");
        assertEquals(EXPECTED_PROGRESS_ROUTES, actualProgress, "CinemaProgressController 进度路由集合不匹配");
    }

    private static Set<String> collectRoutes(Class<?> controller, boolean expectAuthUser) {
        assertTrue(AnnotatedElementUtils.hasAnnotation(controller, RestController.class),
                controller.getSimpleName() + " 必须标注 @RestController");
        assertTrue(AnnotatedElementUtils.hasAnnotation(controller, Validated.class),
                controller.getSimpleName() + " 必须标注 @Validated");
        RequestMapping typeMapping = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
        String prefix = (typeMapping != null && typeMapping.path().length > 0) ? typeMapping.path()[0] : "";

        Set<String> routes = new TreeSet<>();
        for (Method method : controller.getDeclaredMethods()) {
            RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
            if (mapping == null) {
                continue;
            }
            assertTrue(mapping.method().length > 0, method.getName() + " 必须声明 HTTP 方法");
            boolean hasAuthUser = Arrays.stream(method.getParameters())
                    .anyMatch(p -> p.isAnnotationPresent(AuthUser.class));
            boolean hasOptional = Arrays.stream(method.getParameters())
                    .anyMatch(p -> p.isAnnotationPresent(OptionalAuthUser.class));
            assertFalse(hasOptional, method.getName() + " 不需要 @OptionalAuthUser");
            assertEquals(expectAuthUser, hasAuthUser,
                    controller.getSimpleName() + "." + method.getName() + " 鉴权标注不符合预期");

            String[] paths = mapping.path().length > 0 ? mapping.path() : new String[]{""};
            for (RequestMethod httpMethod : mapping.method()) {
                for (String sub : paths) {
                    String route = httpMethod.name() + " " + prefix + sub;
                    assertTrue(routes.add(route), "重复路由：" + route);
                }
            }
        }
        return routes;
    }
}
