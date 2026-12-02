package com.mangashelf;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模块化单体架构门禁（ADR-001 / Wave 1-A）：
 * 1. 硬规则：ingestion 不得反向依赖业务模块；CatalogItemWriter 不得直连 JdbcTemplate 写 works；
 *    除已登记的 config <-> identity 外，顶层模块间禁止任何循环依赖。
 * 2. 冻结基线：对存量 Controller 裸 JdbcTemplate 与跨模块 Repository 依赖实施精确名单冻结，
 *    只允许随后续波次收缩，任何新增违例都会导致构建失败。
 */
class ArchitectureRulesTest {

    private static final String BASE_PKG = "com.mangashelf.";

    /** Wave 1-A 冻结的存量跨模块 Repository 依赖清单（共 16 处；仅允许收缩，禁止新增）。 */
    private static final Set<String> FROZEN_CROSS_MODULE_REPOSITORIES = Set.of(
            "animation.AnimationService -> catalog.CatalogRepository",
            "animation.AnimationService -> storage.AssetRepository",
            "animation.AnimationVerifyHandler -> ingestion.JobRepository",
            "animation.AnimationVerifyHandler -> storage.AssetRepository",
            "catalog.CatalogService -> storage.AssetRepository",
            "catalog.CatalogService -> storage.UploadSessionRepository",
            "catalog.ChapterParseHandler -> storage.AssetRepository",
            "external.ExternalCatalogService -> catalog.CatalogRepository",
            "integration.ExportService -> catalog.CatalogRepository",
            "integration.ExportService -> storage.AssetRepository",
            "integration.PublicationService -> animation.AnimationRepository",
            "retrieval.IndexBuildHandler -> catalog.CatalogRepository",
            "retrieval.IndexBuildHandler -> storage.AssetRepository",
            "retrieval.SearchService -> animation.AnimationRepository",
            "retrieval.SearchService -> catalog.CatalogRepository",
            "storage.UploadService -> ingestion.JobRepository"
    );

    private static JavaClasses imported;

    @BeforeAll
    static void importProductionClasses() {
        imported = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.mangashelf");
    }

    @Test
    void ingestionMustNotDependOnBusinessModules() {
        noClasses()
                .that().resideInAPackage("..ingestion..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..catalog..",
                        "..storage..",
                        "..external..",
                        "..animation..",
                        "..library..",
                        "..retrieval..",
                        "..integration.."
                )
                .because("任务基础设施模块 ingestion 不得反向依赖业务模块（ADR-001）")
                .check(imported);
    }

    @Test
    void catalogItemWriterMustNotWriteWorksViaJdbcTemplate() {
        noClasses()
                .that().haveSimpleName("CatalogItemWriter")
                .should().dependOnClassesThat().areAssignableTo(JdbcTemplate.class)
                .because("works 表仅允许由 catalog 模块写入，external 需通过 CatalogService 公开接口更新（ADR-001）")
                .check(imported);
    }

    @Test
    void controllersMustNotDependOnJdbcTemplate() {
        noClasses()
                .that().haveSimpleNameEndingWith("Controller")
                .should().dependOnClassesThat().areAssignableTo(JdbcTemplate.class)
                .because("全仓 Controller 不得直连 JdbcTemplate，数据访问必须下沉至 Repository/Service（ADR-001）")
                .check(imported);
    }

    @Test
    void bangumiServiceMustNotDependOnJdbcTemplate() {
        noClasses()
                .that().haveSimpleName("BangumiService")
                .should().dependOnClassesThat().areAssignableTo(JdbcTemplate.class)
                .because("bangumi_subjects 数据访问已收口至 BangumiRepository，禁止在 BangumiService 回流裸 SQL")
                .check(imported);
    }

    @Test
    void noNewCrossModuleRepositoryDependenciesBeyondFrozenBaseline() {
        Set<String> observed = new TreeSet<>();
        ArchCondition<JavaClass> onlyFrozenCrossModuleRepositories =
                new ArchCondition<>("only access own module repositories or frozen baseline pairs") {
                    @Override
                    public void check(JavaClass origin, ConditionEvents events) {
                        String originModule = topLevelModule(origin);
                        if (originModule == null) {
                            return;
                        }
                        String originName = topLevelRelativeName(origin);
                        for (Dependency dep : origin.getDirectDependenciesFromSelf()) {
                            JavaClass target = dep.getTargetClass();
                            String targetModule = topLevelModule(target);
                            if (targetModule == null || originModule.equals(targetModule)) {
                                continue;
                            }
                            if (!isRepositoryType(target)) {
                                continue;
                            }
                            String pair = originName + " -> " + topLevelRelativeName(target);
                            observed.add(pair);
                            if (!FROZEN_CROSS_MODULE_REPOSITORIES.contains(pair)) {
                                events.add(SimpleConditionEvent.violated(
                                        origin,
                                        "新增跨模块 Repository 依赖: " + pair + "（应改走归属模块的公开 Service 接口）"
                                ));
                            }
                        }
                    }
                };

        classes()
                .that().resideInAPackage("com.mangashelf..")
                .should(onlyFrozenCrossModuleRepositories)
                .check(imported);

        Set<String> stale = new TreeSet<>(FROZEN_CROSS_MODULE_REPOSITORIES);
        stale.removeAll(observed);
        assertTrue(stale.isEmpty(), "冻结清单中存在已消除的跨模块 Repository 依赖，请同步从白名单删除: " + stale);
    }

    @Test
    void noTopLevelModuleCyclesExceptRegisteredConfigIdentity() {
        Map<String, Set<String>> graph = new HashMap<>();
        for (JavaClass origin : imported) {
            String from = topLevelModule(origin);
            if (from == null) continue;
            graph.computeIfAbsent(from, k -> new TreeSet<>());
            for (Dependency dep : origin.getDirectDependenciesFromSelf()) {
                String to = topLevelModule(dep.getTargetClass());
                if (to == null || from.equals(to)) continue;
                // 历史已知唯一登记例外：config.RequestObservabilityFilter 读取 identity.CurrentUser
                if ("config".equals(from) && "identity".equals(to)) continue;
                graph.get(from).add(to);
            }
        }

        List<String> cycles = new ArrayList<>();
        for (String start : new TreeSet<>(graph.keySet())) {
            List<String> cycle = findShortestCycle(start, graph);
            if (cycle != null) {
                cycles.add(String.join(" -> ", cycle));
            }
        }
        assertTrue(cycles.isEmpty(), "检测到未登记的顶层模块循环依赖: " + cycles);
    }

    private static List<String> findShortestCycle(String start, Map<String, Set<String>> graph) {
        Deque<List<String>> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        for (String next : graph.getOrDefault(start, Set.of())) {
            queue.add(List.of(start, next));
            visited.add(next);
        }
        while (!queue.isEmpty()) {
            List<String> path = queue.poll();
            String last = path.get(path.size() - 1);
            if (last.equals(start)) {
                return path;
            }
            for (String next : graph.getOrDefault(last, Set.of())) {
                if (next.equals(start)) {
                    List<String> cycle = new ArrayList<>(path);
                    cycle.add(start);
                    return cycle;
                }
                if (visited.add(next)) {
                    List<String> nextPath = new ArrayList<>(path);
                    nextPath.add(next);
                    queue.add(nextPath);
                }
            }
        }
        return null;
    }

    private static boolean isRepositoryType(JavaClass target) {
        JavaClass root = topLevelClass(target);
        return root.getSimpleName().endsWith("Repository")
                || root.isAnnotatedWith(Repository.class);
    }

    private static JavaClass topLevelClass(JavaClass clazz) {
        JavaClass current = clazz;
        while (current.getEnclosingClass().isPresent()) {
            current = current.getEnclosingClass().get();
        }
        return current;
    }

    private static String topLevelModule(JavaClass clazz) {
        String pkg = clazz.getPackageName();
        if (!pkg.startsWith(BASE_PKG)) {
            return null;
        }
        String rest = pkg.substring(BASE_PKG.length());
        int dot = rest.indexOf('.');
        return dot < 0 ? rest : rest.substring(0, dot);
    }

    private static String topLevelRelativeName(JavaClass clazz) {
        JavaClass root = topLevelClass(clazz);
        String fqcn = root.getName();
        return fqcn.startsWith(BASE_PKG) ? fqcn.substring(BASE_PKG.length()) : fqcn;
    }
}
