package com.harness;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.springframework.stereotype.Component;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;

/**
 * 全仓架构守门测试（6 模块严格物理分层：server / runtime / core + 三大独立能力域 llm / rag / tools）。
 *
 * 依赖方向总览：
 *   server ──▶ runtime (orchestrator / session / config) ──▶ core (纯内核，零外部框架依赖)
 *     │          ├──▶ tools (知识库 / 未来沙盒与 MCP) ──▶ rag (独立知识库引擎)
 *     │          └──▶ llm   (独立模型网关，实现 core.spi.ModelProvider & rag.spi.EmbeddingProvider)
 *     └──────────────────────────▶ llm / rag
 *
 * 运行方式：IDEA 右键本类 → Run；或命令行 mvn test -Dtest=ArchitectureTest
 */
@AnalyzeClasses(
        packages = "com.harness",
        importOptions = ImportOption.DoNotIncludeTests.class
)
class ArchitectureTest {

    /**
     * 规则 1：6 模块单向分层边界（总守门规则）。
     */
    @ArchTest
    static final ArchRule layers_are_one_way = layeredArchitecture()
            .consideringOnlyDependenciesInLayers()
            .layer("server").definedBy("com.harness.server..")
            .layer("runtime").definedBy("com.harness.runtime..")
            .layer("core").definedBy("com.harness.core..")
            .layer("llm").definedBy("com.harness.llm..")
            .layer("rag").definedBy("com.harness.rag..")
            .layer("tools").definedBy("com.harness.tools..")
            .whereLayer("server").mayNotBeAccessedByAnyLayer()
            .whereLayer("runtime").mayOnlyBeAccessedByLayers("server")
            .whereLayer("tools").mayOnlyBeAccessedByLayers("runtime", "server")
            .whereLayer("llm").mayOnlyBeAccessedByLayers("runtime", "server")
            .whereLayer("rag").mayOnlyBeAccessedByLayers("runtime", "tools", "llm", "server")
            .whereLayer("core").mayOnlyBeAccessedByLayers("runtime", "llm", "tools", "server");

    /**
     * 规则 2：core 不碰基础设施技术（数据库、事务、HTTP）。
     */
    @ArchTest
    static final ArchRule core_has_no_infrastructure = noClasses()
            .that().resideInAPackage("com.harness.core..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "jakarta.persistence..",
                    "org.springframework.data..",
                    "org.springframework.transaction..",
                    "org.springframework.web..",
                    "jakarta.servlet.."
            )
            .because("core 是纯 Agent 原理层，持久化归 runtime/llm/rag，HTTP 归 server");

    /**
     * 规则 3：core 里不许出现 Spring 组件注解（由 runtime.config.HarnessCoreConfig 通过 @Bean 装配）。
     */
    @ArchTest
    static final ArchRule core_has_no_spring_components = noClasses()
            .that().resideInAPackage("com.harness.core..")
            .should().beAnnotatedWith(Component.class)
            .orShould().beMetaAnnotatedWith(Component.class)
            .because("core 对象由 runtime.config 通过 @Bean 显式装配，core 自身不感知 Spring 容器");

    /**
     * 规则 4：纯循环引擎 core.agent 禁止反向依赖任何具体工具包（core.tool）。
     */
    @ArchTest
    static final ArchRule core_agent_loop_is_tool_agnostic = noClasses()
            .that().resideInAPackage("com.harness.core.agent..")
            .should().dependOnClassesThat().resideInAPackage("com.harness.core.tool..")
            .because("core.agent 是纯通用循环引擎，不能硬编码或依赖具体工具");

    /**
     * 规则 5：独立 RAG 模块不反向依赖其他任何内部模块（可随时独立拆成微服务）。
     */
    @ArchTest
    static final ArchRule rag_module_is_isolated = noClasses()
            .that().resideInAPackage("com.harness.rag..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.harness.core..",
                    "com.harness.runtime..",
                    "com.harness.llm..",
                    "com.harness.tools..",
                    "com.harness.server.."
            )
            .because("rag 是独立知识库模块，只能暴露 SPI（EmbeddingProvider），严禁反向耦合其他层");

    /**
     * 规则 6：独立 LLM 模型网关不反向依赖 runtime / tools / server。
     */
    @ArchTest
    static final ArchRule llm_module_is_isolated = noClasses()
            .that().resideInAPackage("com.harness.llm..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.harness.runtime..",
                    "com.harness.tools..",
                    "com.harness.server.."
            )
            .because("llm 是独立模型网关，严禁反向依赖运行时宿主、工具层或 HTTP 层");

    /**
     * 规则 7：独立 Tools 扩展域不反向依赖 runtime / server（未来沙盒与 MCP 工具平级接入）。
     */
    @ArchTest
    static final ArchRule tools_module_is_isolated = noClasses()
            .that().resideInAPackage("com.harness.tools..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.harness.runtime..",
                    "com.harness.server.."
            )
            .because("tools 是外部工具扩展域，不耦合运行时宿主与 HTTP 层");

    /**
     * 规则 8：纯通用 Agent Harness 零 GIS 领域耦合守门——禁止任何 GIS 场景包或地图专用类重新渗入。
     */
    @ArchTest
    static final ArchRule harness_has_no_gis_domain_classes = noClasses()
            .should().resideInAPackage("com.harness.core.scene..")
            .orShould().haveNameMatching(".*(ScenePatch|SceneState|SceneNode|Geocode|Military|GlobeControl|ClientMap|Cesium|LayerTools|EntityPlot).*")
            .because("本仓已纯化为通用 Agent Harness，GIS 能力统一由独立项目 aiforgis 通过 MCP 接入");
}
