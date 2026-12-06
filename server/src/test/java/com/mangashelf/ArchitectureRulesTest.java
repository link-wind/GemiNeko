package com.mangashelf;

import com.mangashelf.config.ExternalHttpClients;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodReference;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.net.http.HttpClient;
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
 * 模块化单体架构门禁（ADR-001 / Wave 1-A ~ 4-B 全部 10 条零例外生效）：
 * 1. config 不得反向依赖任何其他业务或基础设施模块（含 seo）；
 * 2. ingestion 不得反向依赖任何业务模块（含 seo）；
 * 3. CatalogItemWriter 禁止直接依赖 JdbcTemplate 写 works 表；
 * 4. 全仓 Controller 零直连 JdbcTemplate；
 * 5. BangumiService 禁止直接依赖 JdbcTemplate；
 * 6. 全仓零跨模块直连内部 *Repository（跨模块访问一律经由归属模块公开 Service）；
 * 7. 全仓 11 个顶层模块构成严格 DAG（零循环依赖）；
 * 8. 全仓除 ExternalHttpClients 外禁止生产类直接调用或方法引用 HttpClient.newBuilder / newHttpClient；
 * 9. 独立顶层模块 seo 与 external 严禁双向依赖；
 * 10. external 根包禁止残留直属生产类，内部四子包（provider/anime/manga/discovery）构成严格单向分层 DAG。
 */
class ArchitectureRulesTest {

    private static final String BASE_PKG = "com.mangashelf.";

    private static JavaClasses imported;

    @BeforeAll
    static void importProductionClasses() {
        imported = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.mangashelf");
    }

    @Test
    void configMustNotDependOnOtherModules() {
        noClasses()
                .that().resideInAPackage("..config..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..identity..",
                        "..ingestion..",
                        "..catalog..",
                        "..storage..",
                        "..external..",
                        "..animation..",
                        "..library..",
                        "..retrieval..",
                        "..integration..",
                        "..seo.."
                )
                .because("基础设施配置模块 config 不得反向依赖 identity 或业务模块（ADR-001）")
                .check(imported);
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
                        "..integration..",
                        "..seo.."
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
    void noCrossModuleRepositoryDependencies() {
        ArchCondition<JavaClass> onlyOwnModuleRepositories =
                new ArchCondition<>("only access repositories within the same top-level module") {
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
                            events.add(SimpleConditionEvent.violated(
                                    origin,
                                    "禁止跨模块直连 Repository: " + pair + "（应改走归属模块的公开 Service 接口）"
                            ));
                        }
                    }
                };

        classes()
                .that().resideInAPackage("com.mangashelf..")
                .should(onlyOwnModuleRepositories)
                .check(imported);
    }

    @Test
    void noTopLevelModuleCycles() {
        Map<String, Set<String>> graph = new HashMap<>();
        for (JavaClass origin : imported) {
            String from = topLevelModule(origin);
            if (from == null) continue;
            graph.computeIfAbsent(from, k -> new TreeSet<>());
            for (Dependency dep : origin.getDirectDependenciesFromSelf()) {
                String to = topLevelModule(dep.getTargetClass());
                if (to == null || from.equals(to)) continue;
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
        assertTrue(cycles.isEmpty(), "检测到顶层模块循环依赖: " + cycles);
    }

    @Test
    void onlyExternalHttpClientsMayCreateHttpClients() {
        ArchCondition<JavaClass> referenceForbiddenHttpClientFactories =
                new ArchCondition<>("reference HttpClient::newBuilder or HttpClient::newHttpClient") {
                    @Override
                    public void check(JavaClass origin, ConditionEvents events) {
                        for (JavaMethodReference ref : origin.getMethodReferencesFromSelf()) {
                            var target = ref.getTarget();
                            if (HttpClient.class.getName().equals(target.getOwner().getName())
                                    && ("newBuilder".equals(target.getName()) || "newHttpClient".equals(target.getName()))) {
                                events.add(SimpleConditionEvent.satisfied(
                                        origin,
                                        origin.getName() + " 禁止方法引用 HttpClient::" + target.getName()));
                            }
                        }
                    }
                };

        noClasses()
                .that().resideInAPackage("com.mangashelf..")
                .and().doNotHaveFullyQualifiedName(ExternalHttpClients.class.getName())
                .should().callMethod(HttpClient.class, "newBuilder")
                .orShould().callMethod(HttpClient.class, "newHttpClient")
                .orShould(referenceForbiddenHttpClientFactories)
                .because("全仓外部 HTTP 客户端必须统一经由 ExternalHttpClients 工厂创建与关闭（Wave 4-A）")
                .check(imported);
    }

    @Test
    void seoAndExternalMustNotDependOnEachOther() {
        noClasses()
                .that().resideInAPackage("com.mangashelf.seo..")
                .should().dependOnClassesThat().resideInAPackage("com.mangashelf.external..")
                .because("独立 SEO 模块不得依赖 external 模块（Wave 4-B）")
                .check(imported);

        noClasses()
                .that().resideInAPackage("com.mangashelf.external..")
                .should().dependOnClassesThat().resideInAPackage("com.mangashelf.seo..")
                .because("external 模块不得反向依赖独立 SEO 模块（Wave 4-B）")
                .check(imported);
    }

    @Test
    void externalSubpackagesMustFormStrictLayerDag() {
        // 1. external 下全部生产类必须归位五个受控子包，禁止在根包或未登记子包堆积
        classes()
                .that().resideInAPackage("com.mangashelf.external..")
                .should().resideInAnyPackage(
                        "com.mangashelf.external.provider..",
                        "com.mangashelf.external.anime..",
                        "com.mangashelf.external.manga..",
                        "com.mangashelf.external.cinema..",
                        "com.mangashelf.external.discovery.."
                )
                .because("external 下全部生产类必须归位 provider / anime / manga / cinema / discovery 五子包")
                .check(imported);

        // 2. provider 作为最底层外部源防腐层，不得依赖任何上层子包
        noClasses()
                .that().resideInAPackage("com.mangashelf.external.provider..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.mangashelf.external.anime..",
                        "com.mangashelf.external.manga..",
                        "com.mangashelf.external.cinema..",
                        "com.mangashelf.external.discovery.."
                )
                .because("external.provider 必须保持底层无向上依赖")
                .check(imported);

        // 3. anime、manga 与 cinema 为平级领域子包，互不耦合且不得反向依赖 discovery
        noClasses()
                .that().resideInAPackage("com.mangashelf.external.anime..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.mangashelf.external.manga..",
                        "com.mangashelf.external.cinema..",
                        "com.mangashelf.external.discovery.."
                )
                .because("external.anime 仅可向下依赖 external.provider，禁止依赖 manga、cinema 或 discovery")
                .check(imported);

        noClasses()
                .that().resideInAPackage("com.mangashelf.external.manga..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.mangashelf.external.anime..",
                        "com.mangashelf.external.cinema..",
                        "com.mangashelf.external.discovery.."
                )
                .because("external.manga 仅可向下依赖 external.provider，禁止依赖 anime、cinema 或 discovery")
                .check(imported);

        noClasses()
                .that().resideInAPackage("com.mangashelf.external.cinema..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.mangashelf.external.anime..",
                        "com.mangashelf.external.manga..",
                        "com.mangashelf.external.discovery.."
                )
                .because("external.cinema 仅可向下依赖 external.provider，禁止依赖 anime、manga 或 discovery")
                .check(imported);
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
