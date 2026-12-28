package com.learning.ai;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.springframework.stereotype.Component;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;

/**
 * 架构守门测试（对标 ba 的 server → host → core 三层单向依赖）。
 *
 * 它是怎么工作的？
 * 1. @AnalyzeClasses 让 ArchUnit 扫描 com.learning.ai 下所有【已编译的 .class 字节码】
 *    （不是看源码文本，所以全限定名、注解、方法参数里的类型引用都能抓到）；
 * 2. 把每个类"引用了哪些别的类"构建成一张依赖图；
 * 3. 下面每个 @ArchTest 字段就是一条规则，JUnit 会把它当成一个独立的测试用例执行；
 *    一旦有类违规，测试变红，并打印出 "哪个类 → 哪一行 → 引用了什么"。
 *
 * 它不启动 Spring 容器、不连数据库、不调大模型，几秒钟跑完。
 * 运行方式：IDEA 里右键本类 → Run；或命令行 mvn test -Dtest=ArchitectureTest
 */
@AnalyzeClasses(
        packages = "com.learning.ai",
        // 只检查 src/main 的生产代码，测试代码自己可以随便引用
        importOptions = ImportOption.DoNotIncludeTests.class
)
class ArchitectureTest {

    /**
     * 规则 1：三层单向依赖（总规则，一眼看清整体架构）。
     *
     *   server  ──▶  host  ──▶  core
     *      └──────────────────▶  core   （server 也允许直接用 core 的 DTO，如 AgentEvent）
     *
     * - core   只能被 host / server 访问（core 自己不能往上看）；
     * - host   只能被 server 访问；
     * - server 是最外层，谁都不许依赖它。
     *
     * 根包下的 SpringAiLearningApplication 不属于任何层，consideringOnlyDependenciesInLayers()
     * 表示只检查三层之间的依赖，第三方库（Spring、JDK）不在本规则考虑范围内。
     */
    @ArchTest
    static final ArchRule layers_are_one_way = layeredArchitecture()
            .consideringOnlyDependenciesInLayers()
            .layer("server").definedBy("com.learning.ai.server..")
            .layer("host").definedBy("com.learning.ai.host..")
            .layer("core").definedBy("com.learning.ai.core..")
            .layer("rag").definedBy("com.learning.ai.rag..")
            .whereLayer("server").mayNotBeAccessedByAnyLayer()
            .whereLayer("host").mayOnlyBeAccessedByLayers("server")
            .whereLayer("core").mayOnlyBeAccessedByLayers("host", "server")
            .whereLayer("rag").mayOnlyBeAccessedByLayers("host", "server");

    /**
     * 规则 2：core 不碰"基础设施技术"。
     *
     * 为什么？core 是 Agent 原理本身（循环、场景、工具、协议），
     * 它不应该知道数据存在 PG 还是内存、请求来自 HTTP 还是 CLI。
     * - jakarta.persistence / spring-data   → 数据库细节，归 host
     * - spring-transaction                  → 事务边界，归 host
     * - spring-web / jakarta.servlet        → HTTP/SSE 协议，归 server
     *
     * 注意：Spring AI（ChatModel、Message、@Tool）是允许的，
     * 它在 Java 里扮演的就是 ba/core/protocols/llm.py 的角色，不必重新发明。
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
            .because("core 是纯 Agent 原理层，数据库归 host、HTTP 归 server");

    /**
     * 规则 3：core 里不许出现 Spring 组件注解。
     *
     * @Service / @Repository / @Configuration / @RestController 本身都被 @Component 标注过（元注解），
     * 所以 "被 @Component 直接或间接标注" 一条规则就能全部拦住。
     *
     * 为什么？core 的类由 host.config.AiClientConfig 用 @Bean 手动 new 出来，
     * 这样 core 脱离 Spring 容器也能直接 new 出来使用（CLI、单测、未来的 MCP 入口）。
     */
    @ArchTest
    static final ArchRule core_has_no_spring_components = noClasses()
            .that().resideInAPackage("com.learning.ai.core..")
            .should().beAnnotatedWith(Component.class)
            .orShould().beMetaAnnotatedWith(Component.class)
            .because("core 的对象由 host.config 通过 @Bean 装配，core 自身不感知 Spring 容器");

    /**
     * 规则 4：纯循环引擎 core.agent 禁止反向依赖任何具体工具包（core.tool）。
     *
     * 为什么？AgentLoop 只管“推理 → 调工具 → 收尾”通用机制，绝不能写死任何业务工具名或业务提示词；
     * 具体角色（MainGeoAgent、VisionInspectorTool 等）统一放 host.agent 平级复用 AgentLoop。
     */
    @ArchTest
    static final ArchRule core_agent_loop_is_tool_agnostic = noClasses()
            .that().resideInAPackage("com.learning.ai.core.agent..")
            .should().dependOnClassesThat().resideInAPackage("com.learning.ai.core.tool..")
            .because("core.agent 是纯通用循环引擎，不能硬编码或依赖具体业务工具");

    /**
     * 规则 5：独立 RAG 模块双向隔离（不依赖 core/host/server，core 也不依赖 rag）。
     *
     * 为什么？RAG 是可插拔的外挂知识库能力，而非 Agent 内核；
     * 通过 rag.EmbeddingProvider SPI 倒置接入 ModelRouter，未来可直接整体拆成独立微服务。
     */
    @ArchTest
    static final ArchRule rag_module_is_isolated = noClasses()
            .that().resideInAPackage("com.learning.ai.rag..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.learning.ai.core..",
                    "com.learning.ai.host..",
                    "com.learning.ai.server.."
            )
            .because("rag 是独立可拆离的知识库模块，严禁耦合 Agent 内核、宿主层或 HTTP 层");
}
