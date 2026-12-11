package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/** 单测把进程共用权威源换成批次清单，避免 SHARED 去读已删除的运行时正文。 */
public final class PromptAuthorityTestingExtension implements BeforeAllCallback {
    public static void install() {
        PromptAuthority.installSharedTestingLoader(PromptBatchBodies::loadResource);
    }

    @Override
    public void beforeAll(ExtensionContext context) {
        install();
    }
}
