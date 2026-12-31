package com.harness;

import com.harness.core.spi.ContextProvider;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.springframework.stereotype.Component;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;

/**
 * 全仓架构守门测试（8 模块严格物理分层：server / runtime / core + 五大独立能力域 llm / rag / tools / sandbox / mcp）。
 *
 * 依赖方向总览：
 *   server ──▶ runtime (orchestrator / session / context / config) ──▶ core (纯内核，零外部框架依赖)
 *     │          ├──▶ tools   (内置 / 知识库 / 沙盒工具集，只依赖 core SPI) ──▶ rag
 *     │          ├──▶ sandbox (独立 docker-java 沙盒引擎，只实现 core.spi.ExecutionRuntime)
 *     │          ├──▶ mcp     (独立 MCPHub 客户端引擎，只实现 core.spi.McpCatalog 与注册 ToolProvider)
 *     │          └──▶ llm     (独立模型网关，实现 core.spi.ModelProvider & rag.spi.EmbeddingProvider)
 *     └──────────────────────────▶ llm / rag / tools / sandbox / mcp
 *
 * 运行方式：IDEA 右键本类 → Run；或命令行 mvn test -Dtest=ArchitectureTest
 */
@AnalyzeClasses(
        packages = "com.harness",
        importOptions = ImportOption.DoNotIncludeTests.class
)
class ArchitectureTest {

    /**
     * 规则 1：8 模块单向分层边界（总守门规则）。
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
            .layer("sandbox").definedBy("com.harness.sandbox..")
            .layer("mcp").definedBy("com.harness.mcp..")
            .whereLayer("server").mayNotBeAccessedByAnyLayer()
            .whereLayer("runtime").mayOnlyBeAccessedByLayers("server")
            .whereLayer("tools").mayOnlyBeAccessedByLayers("runtime", "server")
            .whereLayer("llm").mayOnlyBeAccessedByLayers("runtime", "server")
            .whereLayer("sandbox").mayOnlyBeAccessedByLayers("runtime", "server")
            .whereLayer("mcp").mayOnlyBeAccessedByLayers("runtime", "server")
            .whereLayer("rag").mayOnlyBeAccessedByLayers("runtime", "tools", "llm", "server")
            .whereLayer("core").mayOnlyBeAccessedByLayers("runtime", "llm", "tools", "sandbox", "mcp", "server");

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
     * 规则 4：全仓禁用 Spring AI @Tool / @ToolParam 注解反射，强制统一走自研 ToolProvider + ToolRegistry（支撑 MCPHub 动态聚合）。
     */
    @ArchTest
    static final ArchRule no_spring_ai_tool_annotations = noClasses()
            .that().resideInAPackage("com.harness..")
            .should().dependOnClassesThat().resideInAPackage("org.springframework.ai.tool.annotation..")
            .because("工具层已全面切换至自研 ToolProvider + ToolRegistry，严禁回退使用 @Tool 注解反射");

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

    /**
     * 规则 9：工具提供方与上下文切片提供方严格分离（工具只管执行动作，上下文切片归 runtime/context/ 装配）。
     */
    @ArchTest
    static final ArchRule tools_do_not_implement_context_provider = noClasses()
            .that().resideInAPackage("com.harness.tools..")
            .should().implement(ContextProvider.class)
            .because("tools 层只负责 ToolProvider 工具定义与执行；动态上下文切片提供者应独立放在 runtime.context 中");

    /**
     * 规则 10：独立 Sandbox 执行引擎不反向依赖其他能力域或宿主/协议层（工具层只能通过 core.spi.ExecutionRuntime 解耦调用）。
     */
    @ArchTest
    static final ArchRule sandbox_module_is_isolated = noClasses()
            .that().resideInAPackage("com.harness.sandbox..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.harness.runtime..",
                    "com.harness.tools..",
                    "com.harness.llm..",
                    "com.harness.rag..",
                    "com.harness.mcp..",
                    "com.harness.server.."
            )
            .because("sandbox 是独立沙盒执行引擎，只实现 core.spi.ExecutionRuntime，严禁反向耦合其他能力域或宿主层");

    /**
     * 规则 11：独立 MCPHub 客户端域不反向依赖其他能力域或宿主/协议层（仅实现 core.spi.McpCatalog 并向 core.spi.ToolRegistry 热注册工具）。
     */
    @ArchTest
    static final ArchRule mcp_module_is_isolated = noClasses()
            .that().resideInAPackage("com.harness.mcp..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.harness.runtime..",
                    "com.harness.tools..",
                    "com.harness.llm..",
                    "com.harness.rag..",
                    "com.harness.sandbox..",
                    "com.harness.server.."
            )
            .because("mcp 是独立 MCPHub 客户端域，只依赖 harness-core SPI，严禁反向耦合其他能力域或宿主层");
}
