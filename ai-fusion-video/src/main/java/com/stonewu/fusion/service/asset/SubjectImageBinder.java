package com.stonewu.fusion.service.asset;

import cn.hutool.core.util.StrUtil;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 主体 → 参考图编号绑定器
 * <p>
 * 场景：多模态参考生成时，模型按 referenceImageUrls 顺序识别为「图片1/图片2…」。
 * Agent 写提示词时并不知道系统最终注入了哪些资产图、注入到第几位，靠自己猜编号极易串图。
 * 因此约定：Agent 只用主体名描述，由本工具按**真实注入顺序**把首次出现的主体名标注为「主体名（图片N）」。
 * <p>
 * 保守原则（宁可少标，不可错标）：
 * <ul>
 *   <li>提示词中已出现「图片N」→ 视为调用方自行编号，整体不介入</li>
 *   <li>主体名少于 2 个字不标注（单字极易误伤）</li>
 *   <li>长名优先匹配并占用字符区间，避免「男主」二次命中「男主家」</li>
 *   <li>每个主体只标注首次出现处</li>
 * </ul>
 */
public final class SubjectImageBinder {

    /** 提示词中已存在的「图片N」写法 */
    private static final Pattern IMAGE_REF_PATTERN = Pattern.compile("图片\\s*\\d+");

    /** 主体名最短长度（按字符数） */
    private static final int MIN_NAME_LENGTH = 2;

    private SubjectImageBinder() {
    }

    /**
     * 一个绑定关系
     *
     * @param subjectName 主体名（资产名）
     * @param imageIndex  该主体对应参考图的序号（1 起）
     */
    public record Binding(String subjectName, int imageIndex) {
    }

    /**
     * 把文本中首次出现的主体名标注成「主体名（图片N）」。
     *
     * @param text     原始提示词
     * @param bindings 绑定关系（顺序无关，内部会按名字长度降序处理）
     * @return 标注后的提示词；无可标注内容时原样返回（同一对象或等值字符串）
     */
    public static String bind(String text, List<Binding> bindings) {
        if (StrUtil.isBlank(text) || bindings == null || bindings.isEmpty()) {
            return text;
        }
        if (IMAGE_REF_PATTERN.matcher(text).find()) {
            return text;
        }

        List<Binding> sorted = bindings.stream()
                .filter(b -> b != null && StrUtil.isNotBlank(b.subjectName())
                        && b.subjectName().trim().length() >= MIN_NAME_LENGTH)
                .sorted(Comparator.comparingInt((Binding b) -> b.subjectName().trim().length()).reversed())
                .toList();
        if (sorted.isEmpty()) {
            return text;
        }

        List<int[]> occupied = new ArrayList<>();
        List<int[]> inserts = new ArrayList<>();
        for (Binding binding : sorted) {
            String name = binding.subjectName().trim();
            String marker = marker(binding.imageIndex());
            int from = 0;
            int idx = -1;
            while (from <= text.length()) {
                idx = text.indexOf(name, from);
                if (idx < 0) {
                    break;
                }
                final int start = idx;
                final int end = idx + name.length();
                boolean overlap = occupied.stream().anyMatch(r -> start < r[1] && end > r[0]);
                if (!overlap) {
                    break;
                }
                from = idx + 1;
            }
            if (idx < 0) {
                continue;
            }
            occupied.add(new int[]{idx, idx + name.length()});
            if (text.startsWith(marker, idx + name.length())) {
                // 已经是「主体名（图片N）」，无需重复标注
                continue;
            }
            inserts.add(new int[]{idx + name.length(), binding.imageIndex()});
        }
        if (inserts.isEmpty()) {
            return text;
        }

        // 从后往前插入，避免插入引起的索引偏移
        inserts.sort((a, b) -> Integer.compare(b[0], a[0]));
        StringBuilder sb = new StringBuilder(text);
        for (int[] ins : inserts) {
            sb.insert(ins[0], marker(ins[1]));
        }
        return sb.toString();
    }

    private static String marker(int imageIndex) {
        return "（图片" + imageIndex + "）";
    }
}
