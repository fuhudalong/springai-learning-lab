package com.learning.ai;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.springframework.stereotype.Component;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;

/**
 * 架构守门测试（6 包清晰分层：server / host / core + 三大独立能力域 llm / rag / tool）。
 *
 * 依赖方向总览：
 *   server ──▶ host (agent / run / session / config) ──▶ core (纯内核，零外部依赖)
 *     │          ├──▶ tool (外部工具 / 未来 MCP) ──▶ rag (独立知识库，JPA 仓库层)
 *     │          └──▶ llm  (独立模型网关，实现 core.ModelProvider & rag.EmbeddingProvider)
 *     └─────────────────────────▶ llm / rag
 *
 * 它不启动 Spring 容器、不连数据库、不调大模型，几秒钟跑完。
 * 运行方式：IDEA 里右键本类 → Run；或命令行 mvn test -Dtest=ArchitectureTest
 */
@AnalyzeClasses(
        packages = "com.learning.ai",
        importOptions = ImportOption.DoNotIncludeTests.class
)
class ArchitectureTest {

    /**
     * 规则 1：6 包单向分层边界（总守门规则）。
     *
     * - server 是最外层 HTTP/SSE 协议壳，任何层都不得反向依赖它；
     * - host   是 Agent 运行时宿主（编排、运行锁、会话），只允许被 server 调用；
     * - tool   是外部工具扩展域（地理编码、知识库检索、未来 MCP），只允许被 host / server 调用；
     * - llm    是独立模型网关，实现 core.ModelProvider 与 rag.EmbeddingProvider，只允许被 host / server 调用；
     * - rag    是独立知识库引擎，只允许被 host / tool / llm(仅 SPI) / server 调用；
     * - core   是纯 Agent 内核，只能被 host / llm(仅协议 SPI) / server 访问，自身严禁依赖任何外部层。
     */
    @ArchTest
    static final ArchRule layers_are_one_way = layeredArchitecture()
            .consideringOnlyDependenciesInLayers()
            .layer("server").definedBy("com.learning.ai.server..")
            .layer("host").definedBy("com.learning.ai.host..")
            .layer("core").definedBy("com.learning.ai.core..")
            .layer("llm").definedBy("com.learning.ai.llm..")
            .layer("rag").definedBy("com.learning.ai.rag..")
            .layer("tool").definedBy("com.learning.ai.tool..")
            .whereLayer("server").mayNotBeAccessedByAnyLayer()
            .whereLayer("host").mayOnlyBeAccessedByLayers("server")
            .whereLayer("tool").mayOnlyBeAccessedByLayers("host", "server")
            .whereLayer("llm").mayOnlyBeAccessedByLayers("host", "server")
            .whereLayer("rag").mayOnlyBeAccessedByLayers("host", "tool", "llm", "server")
            .whereLayer("core").mayOnlyBeAccessedByLayers("host", "llm", "server");

    /**
     * 规则 2：core 不碰基础设施技术（数据库、事务、HTTP）。
     */
    @ArchTest
    static final ArchRule core_has_no_infrastructure = noClasses()
            .that().resideInAPackage("com.learning.ai.core..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "jakarta.persistence..",
                    "org.springframework.data..",
                    "org.springframework.transaction..",
                    "org.springframework.web..",
                    "jakarta.servlet.."
            )
            .because("core 是纯 Agent 原理层，数据库归 host/llm/rag，HTTP 归 server");

    /**
     * 规则 3：core 里不许出现 Spring 组件注解（由 host.config 通过 @Bean 装配）。
     */
    @ArchTest
    static final ArchRule core_has_no_spring_components = noClasses()
            .that().resideInAPackage("com.learning.ai.core..")
            .should().beAnnotatedWith(Component.class)
            .orShould().beMetaAnnotatedWith(Component.class)
            .because("core 的对象由 host.config 通过 @Bean 装配，core 自身不感知 Spring 容器");

    /**
     * 规则 4：纯循环引擎 core.agent 禁止反向依赖任何具体工具包（core.tool）。
     */
    @ArchTest
    static final ArchRule core_agent_loop_is_tool_agnostic = noClasses()
            .that().resideInAPackage("com.learning.ai.core.agent..")
            .should().dependOnClassesThat().resideInAPackage("com.learning.ai.core.tool..")
            .because("core.agent 是纯通用循环引擎，不能硬编码或依赖具体业务工具");

    /**
     * 规则 5：独立 RAG 模块不反向依赖 core / host / llm / tool / server（可随时整体拆成独立服务）。
     */
    @ArchTest
    static final ArchRule rag_module_is_isolated = noClasses()
            .that().resideInAPackage("com.learning.ai.rag..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.learning.ai.core..",
                    "com.learning.ai.host..",
                    "com.learning.ai.llm..",
                    "com.learning.ai.tool..",
                    "com.learning.ai.server.."
            )
            .because("rag 是独立知识库模块，只能暴露 SPI（如 EmbeddingProvider），严禁反向耦合其他层");

    /**
     * 规则 6：独立 LLM 模型网关不反向依赖 host / tool / server。
     */
    @ArchTest
    static final ArchRule llm_module_is_isolated = noClasses()
            .that().resideInAPackage("com.learning.ai.llm..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.learning.ai.host..",
                    "com.learning.ai.tool..",
                    "com.learning.ai.server.."
            )
            .because("llm 是独立模型网关，严禁反向依赖运行时宿主、工具层或 HTTP 层");

    /**
     * 规则 7：独立 Tool 扩展域不反向依赖 host / server（未来 MCP 工具可无缝平级接入）。
     */
    @ArchTest
    static final ArchRule tool_module_is_isolated = noClasses()
            .that().resideInAPackage("com.learning.ai.tool..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.learning.ai.host..",
                    "com.learning.ai.server.."
            )
            .because("tool 是外部工具扩展域，不耦合运行时宿主与 HTTP 层");

    /**
     * 规则 8：纯通用 Agent Harness 零 GIS 领域耦合守门——禁止任何 GIS 场景包或地图专用类重新渗入。
     */
    @ArchTest
    static final ArchRule harness_has_no_gis_domain_classes = noClasses()
            .should().resideInAPackage("com.learning.ai.core.scene..")
            .orShould().haveNameMatching(".*(ScenePatch|SceneState|SceneNode|Geocode|Military|GlobeControl|ClientMap|Cesium|LayerTools|EntityPlot).*")
            .because("本仓已纯化为通用 Agent Harness，GIS 能力未来统一由独立项目 aiforgis 通过 MCP 接入");
}
