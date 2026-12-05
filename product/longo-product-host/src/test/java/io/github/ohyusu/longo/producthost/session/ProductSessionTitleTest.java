package io.github.ohyusu.longo.producthost.session;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductSessionTitleTest {
    @Test
    void derivesProductLanguageFromStructuredEnglishAndChinesePrompts() {
        assertThat(ProductSessionTitle.fallback(
                """
                # Task

                `Calculator.add(2, 3)` returns the wrong value

                ## Constraints
                Keep the public API.
                """))
            .isEqualTo("Calculator.add(2, 3) returns the wr…");
        assertThat(ProductSessionTitle.fallback("""
                # 任务

                **修复订单服务的并发重复提交问题**
                """))
            .isEqualTo("修复订单服务的并发重复提交问题");
        assertThat(ProductSessionTitle.fallback("Goal: preserve restart-safe approval evidence"))
            .isEqualTo("preserve restart-safe approval evid…");
    }

    @Test
    void fallbackIsDisplaySafeAndDoesNotSplitUnicodeCodePoints() {
        String prompt = "\u001B]0;deceptive\u0007# Task\n" + "修复 🚀".repeat(80) + "\u202Ehidden";

        String title = ProductSessionTitle.fallback(prompt);

        assertThat(title).doesNotContain("deceptive", "\u001B", "\u202E");
        assertThat(title.codePointCount(0, title.length())).isLessThanOrEqualTo(36);
        assertThat(title).endsWith("…");
        assertThat(title.codePoints()).noneMatch(value -> value >= Character.MIN_SURROGATE
                && value <= Character.MAX_SURROGATE);
    }

    @Test
    void generatedTitleRemovesModelEnvelopeAndStaysNavigationSized() {
        assertThat(ProductSessionTitle.generated("  “优化任务标题。”  ")).isEqualTo("优化任务标题");
        String title = ProductSessionTitle.generated("修复中文标题生成与侧栏展示体验".repeat(8));
        assertThat(title.codePointCount(0, title.length())).isLessThanOrEqualTo(36);
        assertThat(title).endsWith("…");
        assertThatThrownBy(() -> ProductSessionTitle.generated("\u202E\u0000"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("visible");
    }

    @Test
    void userRenameCollapsesWhitespaceButRejectsEmptyOrOversizedInput() {
        assertThat(ProductSessionTitle.user("  修复订单  \n  并发问题  ")).isEqualTo("修复订单 并发问题");
        assertThatThrownBy(() -> ProductSessionTitle.user("\u202E\u0000"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("visible");
        assertThatThrownBy(() -> ProductSessionTitle.user("a".repeat(161)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("160");
    }
}
