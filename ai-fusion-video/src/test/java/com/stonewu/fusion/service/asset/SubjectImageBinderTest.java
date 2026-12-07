package com.stonewu.fusion.service.asset;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link SubjectImageBinder} 单测：锁定「主体名 → 图片N」标注的保守边界
 */
class SubjectImageBinderTest {

    @Test
    @DisplayName("首次出现即标注，后续出现不重复标注")
    void bindFirstOccurrenceOnly() {
        String text = "男主站在门口，男主回头看了一眼。";
        String result = SubjectImageBinder.bind(text, List.of(
                new SubjectImageBinder.Binding("男主", 2)));
        assertEquals("男主（图片2）站在门口，男主回头看了一眼。", result);
    }

    @Test
    @DisplayName("长名优先，短名不得二次命中已占用的区间")
    void longerNameWinsAndNoDoubleMatch() {
        String text = "男主家客厅里，男主回头。";
        String result = SubjectImageBinder.bind(text, List.of(
                new SubjectImageBinder.Binding("男主", 2),
                new SubjectImageBinder.Binding("男主家", 3)));
        assertEquals("男主家（图片3）客厅里，男主（图片2）回头。", result);
    }

    @Test
    @DisplayName("对白写法同样标注（正文首个出现处）")
    void bindDialogueSpeaker() {
        String text = "两人在巷口对峙。对白：男主：我终于找到你了。";
        String result = SubjectImageBinder.bind(text, List.of(
                new SubjectImageBinder.Binding("男主", 2)));
        assertEquals("两人在巷口对峙。对白：男主（图片2）：我终于找到你了。", result);
    }

    @Test
    @DisplayName("文本已含「图片N」时不介入，避免双重编号")
    void skipWhenAgentAlreadyNumbered() {
        String text = "参考图片2中的角色形象，站在门口。";
        String result = SubjectImageBinder.bind(text, List.of(
                new SubjectImageBinder.Binding("男主", 2)));
        assertEquals(text, result);
    }

    @Test
    @DisplayName("已带标注则跳过，保持幂等")
    void idempotentWhenAlreadyAnnotated() {
        String text = "男主（图片2）站在门口。";
        String result = SubjectImageBinder.bind(text, List.of(
                new SubjectImageBinder.Binding("男主", 2)));
        assertEquals(text, result);
    }

    @Test
    @DisplayName("单字主体名不标注，避免误伤")
    void skipSingleCharName() {
        String text = "他站在门口。";
        String result = SubjectImageBinder.bind(text, List.of(
                new SubjectImageBinder.Binding("他", 2)));
        assertEquals(text, result);
    }

    @Test
    @DisplayName("主体名不在文本中时安全跳过，其余主体照常标注")
    void skipMissingNameButBindOthers() {
        String text = "女孩站在窗边，木质书桌摆在身后。";
        String result = SubjectImageBinder.bind(text, List.of(
                new SubjectImageBinder.Binding("男主", 2),
                new SubjectImageBinder.Binding("木质书桌", 3)));
        assertEquals("女孩站在窗边，木质书桌（图片3）摆在身后。", result);
    }

    @Test
    @DisplayName("多个主体各自标注，编号互不干扰")
    void bindMultipleSubjects() {
        String text = "男主推门走进教室，木质书桌被撞倒。";
        String result = SubjectImageBinder.bind(text, List.of(
                new SubjectImageBinder.Binding("男主", 2),
                new SubjectImageBinder.Binding("木质书桌", 3),
                new SubjectImageBinder.Binding("教室", 4)));
        assertEquals("男主（图片2）推门走进教室（图片4），木质书桌（图片3）被撞倒。", result);
    }

    @Test
    @DisplayName("空输入与空绑定原样返回")
    void handleEmpty() {
        assertEquals("", SubjectImageBinder.bind("", List.of(new SubjectImageBinder.Binding("男主", 2))));
        assertEquals("男主站在门口。", SubjectImageBinder.bind("男主站在门口。", List.of()));
        assertEquals(null, SubjectImageBinder.bind(null, List.of(new SubjectImageBinder.Binding("男主", 2))));
    }
}
