package io.patchbridge.agent.starter.web;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import io.patchbridge.agent.core.audit.AuditEvent;
import io.patchbridge.agent.core.auth.CurrentUserProvider;
import io.patchbridge.agent.core.compaction.ContextCompactionSettings;
import io.patchbridge.agent.core.conversation.ConversationRepository;
import io.patchbridge.agent.core.invocation.ModelInvocationPipeline;
import io.patchbridge.agent.core.model.*;
import io.patchbridge.agent.core.model.target.*;
import io.patchbridge.agent.core.user.UserContext;
import io.patchbridge.agent.starter.PatchBridgeAgentAutoConfiguration;
import io.patchbridge.agent.starter.PatchBridgeAgentProperties;
import io.patchbridge.agent.starter.audit.AuditRecorder;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;

/**
 * 静默上游的真实 Servlet 断开测试：MockMvc 没有 TCP 断开，无法覆盖本轮取消缺陷。
 * 使用随机本机端口与不产生内容的 Adapter，验证注释心跳触发取消和唯一 ABORTED 审计。
 */
@SpringBootTest(classes = ModelStreamDisconnectTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ModelStreamDisconnectTest {
    /** 每个用例独立监听本机随机端口，不依赖开发中的 Demo。 */
    @LocalServerPort private int port;
    /** 控制静默上游并观察实际取消，而不是根据浏览器 Abort 推断。 */
    @Autowired private SilentAdapter adapter;
    /** 审计在上游取消之后完成，独立等待保证断言没有时序竞争。 */
    @Autowired private AuditProbe audits;

    /** 即使模型没有增量，客户端断开也应取消原调用，心跳不能变成模型 data 帧。 */
    @Test
    void disconnectCancelsSilentUpstreamAndAuditsExactlyOnce() throws Exception {
        OkHttpClient client = new OkHttpClient.Builder().readTimeout(20, TimeUnit.SECONDS).build();
        String body = "{\"request\":{\"responseMessageId\":\"response-1\","
                + "\"modelTarget\":{\"targetId\":\"silent\",\"routingRevision\":1},"
                + "\"messages\":[{\"id\":\"user-1\",\"role\":\"user\","
                + "\"blocks\":[{\"type\":\"text\",\"text\":\"测试静默上游\"}]}],"
                + "\"tools\":[],\"modelState\":null}}";
        Call call = client.newCall(new Request.Builder()
                .url("http://127.0.0.1:" + port + "/ai/model/stream")
                .post(RequestBody.create(MediaType.parse("application/json"), body)).build());
        try (Response response = call.execute()) {
            assertEquals(200, response.code());
            assertEquals(":keepalive", response.body().source().readUtf8Line());
            assertEquals(1, adapter.started.get());
            call.cancel();
            assertTrue(adapter.cancelled.await(15, TimeUnit.SECONDS), "静默流断开后必须取消真实上游");
            assertTrue(audits.recorded.await(5, TimeUnit.SECONDS));
            assertEquals(1, adapter.cancels.get());
            assertEquals(1, audits.count.get());
            assertEquals("ABORTED", audits.event.get().getErrorCode());
        } finally {
            call.cancel();
            client.connectionPool().evictAll();
            client.dispatcher().executorService().shutdownNow();
        }
    }

    /** 只装配被验证的 MVC 入口；不启用业务数据库、宿主安全或默认真实模型。 */
    @Configuration
    @EnableAutoConfiguration(exclude = {PatchBridgeAgentAutoConfiguration.class,
            DataSourceAutoConfiguration.class, SecurityAutoConfiguration.class})
    @Import(ModelStreamController.class)
    static class TestApp {
        /** 所有请求明确使用同一静默模型替身。 */
        @Bean SilentAdapter silentAdapter() { return new SilentAdapter(); }

        /** 可信测试用户由服务端创建，客户端请求不携带身份。 */
        @Bean CurrentUserProvider userProvider() {
            return context -> UserContext.builder().userId("disconnect-test").username("tester").build();
        }

        /** 路由仍经过真实 Catalog，测试不跳过目标解析。 */
        @Bean ModelProviderRouter router(SilentAdapter adapter) {
            ModelTargetRef ref = new ModelTargetRef("silent", 1);
            ResolvedModelTarget target = new ResolvedModelTarget(ref, "静默测试", "test", true,
                    true, true, new ContextCompactionSettings(10000, 2000, 1000), adapter);
            return new ModelProviderRouter(new ImmutableModelTargetCatalog(Collections.singletonList(target), ref),
                    (access, selected) -> true);
        }

        /** 使用真正的调用生命周期，才能检验下游取消是否到达 Adapter。 */
        @Bean ModelInvocationPipeline pipeline(ModelProviderRouter router) {
            return new ModelInvocationPipeline(router, Collections.emptyList());
        }

        /** 草稿没有持久化目标，只替换不会被调用的仓库 Port。 */
        @Bean ModelConversationService conversations(ModelProviderRouter router) {
            return new ModelConversationService(mock(ConversationRepository.class), user -> user.getUserId(), router);
        }

        /** 接收最终模型审计，证明取消没有被误报为正常完成。 */
        @Bean AuditProbe auditProbe() { return new AuditProbe(); }

        /** 关闭正文采集，测试只依赖审计终态和次数。 */
        @Bean AuditRecorder recorder(AuditProbe probe) {
            PatchBridgeAgentProperties.Audit settings = new PatchBridgeAgentProperties().getAudit();
            settings.setEnabled(true);
            return new AuditRecorder(event -> {
                probe.event.set(event);
                probe.count.incrementAndGet();
                probe.recorded.countDown();
            }, (event, summary) -> summary, new ObjectMapper(), settings);
        }
    }

    /** 没有任何 Provider 回调，断开只能依靠下游写入检测。 */
    static final class SilentAdapter implements ModelProtocolAdapter {
        /** 确认 HTTP 响应背后真实模型调用已开始。 */
        final AtomicInteger started = new AtomicInteger();
        /** 重复取消会暴露生命周期重复终止。 */
        final AtomicInteger cancels = new AtomicInteger();
        /** 只由模型取消句柄解除等待，不依赖 Servlet 的表面终态。 */
        final CountDownLatch cancelled = new CountDownLatch(1);

        /** 此测试只检查传输生命周期，编码由协议契约测试负责。 */
        @Override public void validate(ModelRequest request) { }
        /** 返回可观察句柄但一直保持静默，重现停止按钮已返回而上游仍运行的缺陷。 */
        @Override public ModelCall stream(ModelRequest request, ModelStreamListener listener) {
            started.incrementAndGet();
            return () -> { cancels.incrementAndGet(); cancelled.countDown(); };
        }
        /** 本测试请求没有私有模型状态。 */
        @Override public ModelState project(ModelState state, List<AgentMessage> messages) { return state; }
    }

    /** 审计观察只保留结构对象在测试内存中。 */
    static final class AuditProbe {
        /** 最终结果的到达门，避免取消回调与审计写入先后造成误判。 */
        final CountDownLatch recorded = new CountDownLatch(1);
        /** 终态最多写一次审计。 */
        final AtomicInteger count = new AtomicInteger();
        /** 用于确认取消错误码，没有正文或凭据。 */
        final AtomicReference<AuditEvent> event = new AtomicReference<AuditEvent>();
    }
}
