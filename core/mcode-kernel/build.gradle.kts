plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(17)
}

// :core:mcode-kernel —— Mcode 推理内核（RK-Spec 1.2.1）的协议与闭环契约库。
//
// 纯 Kotlin JVM、零 Android 依赖，且刻意不依赖 :core:agent-engine / :core:tool-registry /
// :core:llm-adapter：内核是「黑盒」，宿主经端口（ModelGateway / ToolDispatcher /
// AssemblyRefresher / ClarificationPort）接入；现有引擎后续以 Strangler Fig 方式消费
// 本模块（方向只能是 engine -> kernel，不能反向），所以这里不引任何既有引擎类型。
//
// 依赖只有 coroutines + serialization-json：事件流、流式累积、严格 JSON 契约
// （additionalProperties:false = ignoreUnknownKeys=false）全部建立在这两件之上。
dependencies {
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)

    // 测试纪律与 :core:agent-engine 一致：JUnit4 + kotlinx-coroutines-test（runTest），
    // 手写 fake、注入假钟（() -> Long），无 mock 框架、无 runBlocking / Thread.sleep。
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}

// CI 诊断：测试失败输出完整异常（message + stack）—— 本仓无 JDK 本地验证，
// CI 日志是唯一失败原因来源（默认单行 class+line 不足以定位）。
tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }
}
