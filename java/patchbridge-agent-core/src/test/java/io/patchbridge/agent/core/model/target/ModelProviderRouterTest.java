package io.patchbridge.agent.core.model.target;

import static org.junit.jupiter.api.Assertions.*;

import io.patchbridge.agent.core.compaction.ContextCompactionSettings;
import io.patchbridge.agent.core.model.*;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** 路由的精确目标边界：失败不能回退到默认目标，也不能提前触发协议调用。 */
class ModelProviderRouterTest {
    /** 测试默认目标的引用。 */
    private static final ModelTargetRef DEFAULT = new ModelTargetRef("primary", 2);

    /** 测试禁用目标的引用。 */
    private static final ModelTargetRef DISABLED = new ModelTargetRef("disabled", 1);

    /** 不存在、停用、过期和无权限均在选择 Adapter 前明确失败。 */
    @Test
    void rejectsUnavailableTargetsWithoutFallback() {
        AtomicInteger calls = new AtomicInteger();
        ResolvedModelTarget active = target(DEFAULT, true, calls);
        ResolvedModelTarget disabled = target(DISABLED, false, calls);
        ModelTargetCatalog catalog =
                new ImmutableModelTargetCatalog(Arrays.asList(active, disabled), DEFAULT);
        ModelProviderRouter router = new ModelProviderRouter(catalog, (access, target) -> true);
        ModelAccessContext access = ModelAccessContext.trustedJvm();

        assertEquals(
                "MODEL_TARGET_NOT_FOUND",
                code(() -> router.resolve(new ModelTargetRef("missing", 1), access)));
        assertEquals("MODEL_TARGET_DISABLED", code(() -> router.resolve(DISABLED, access)));
        assertEquals(
                "MODEL_TARGET_REVISION_MISMATCH",
                code(() -> router.resolve(new ModelTargetRef("primary", 1), access)));
        ModelProviderRouter forbidden =
                new ModelProviderRouter(catalog, (context, target) -> false);
        assertEquals("MODEL_TARGET_FORBIDDEN", code(() -> forbidden.resolve(DEFAULT, access)));
        assertNull(forbidden.defaultTarget(access));
        assertEquals(0, calls.get());
    }

    /** 为真实 Router 创建可计数的协议边界。 */
    private static ResolvedModelTarget target(
            ModelTargetRef ref, boolean enabled, AtomicInteger calls) {
        ModelProtocolAdapter adapter =
                new ModelProtocolAdapter() {
                    /** 拒绝路径不能进行协议预检。 */
                    @Override
                    public void validate(ModelRequest request) {
                        calls.incrementAndGet();
                    }

                    /** 拒绝路径不能发起模型调用。 */
                    @Override
                    public ModelCall stream(ModelRequest request, ModelStreamListener listener) {
                        calls.incrementAndGet();
                        return () -> {};
                    }

                    /** 本用例不处理私有状态。 */
                    @Override
                    public ModelState project(ModelState state, List<AgentMessage> messages) {
                        calls.incrementAndGet();
                        return state;
                    }
                };
        return new ResolvedModelTarget(
                ref,
                ref.getTargetId(),
                "test",
                enabled,
                true,
                true,
                new ContextCompactionSettings(100000, 20000, 10000),
                adapter);
    }

    /** 只比较稳定错误码，不把文案作为运行契约。 */
    private static String code(Runnable action) {
        return assertThrows(ModelTargetException.class, action::run).getCode();
    }
}
