package com.stonewu.fusion.service.asset;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.entity.asset.Asset;
import com.stonewu.fusion.entity.asset.AssetItem;
import com.stonewu.fusion.entity.storyboard.StoryboardItem;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 分镜关联资产 → 生成参考素材解析器
 * <p>
 * 职责：把分镜条目上挂的「出场角色 / 场景 / 道具」（afv_asset_item.id）解析成可用的参考图列表，
 * 供视频（以及后续图片）生成工具自动注入，避免完全依赖 Agent 自觉传参。
 * <p>
 * 资产用途标签（写在 afv_asset_item.properties 里，无需建表）：
 * <ul>
 *   <li>{@code "usage":"anchor"} —— 锚定图（如真人脸经彩铅手绘风格化后的图），优先注入</li>
 *   <li>{@code "usage":"reference"} —— 普通参考图，可注入</li>
 *   <li>{@code "usage":"skip"} —— 明确不注入（例如原始真人照片）</li>
 * </ul>
 * 兼容键名：usage / usageTag / generationUsage / referenceUsage。
 * <p>
 * 未打标签时的默认策略：
 * <ul>
 *   <li>scene / prop → 注入（有利于场景与道具一致性）</li>
 *   <li>character → <b>默认不注入</b>（规避真人人脸合规限制），仅当子资产本身是风格化/手绘/锚定图时才注入</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class StoryboardReferenceAssetResolver {

    public static final String USAGE_ANCHOR = "anchor";
    public static final String USAGE_REFERENCE = "reference";
    public static final String USAGE_SKIP = "skip";

    /** properties 中用途标签的候选键名 */
    private static final String[] USAGE_KEYS = {"usage", "usageTag", "generationUsage", "referenceUsage"};

    /** 判定子资产是否为「风格化/手绘/锚定」图的关键词（itemType 或 properties 命中即可） */
    private static final String[] STYLIZED_ITEM_TYPE_HINTS = {
            "anchor", "hand", "sketch", "crayon", "styliz", "draw", "style"
    };

    private final AssetService assetService;

    /**
     * 解析结果：一张可注入的参考图
     *
     * @param assetItemId 子资产ID
     * @param assetId     主资产ID
     * @param assetType   资产大类：character / scene / prop ...
     * @param assetName   资产名称
     * @param itemType    子资产类型：front / side / original / anchor ...
     * @param usage       用途标签：anchor / reference
     * @param imageUrl    可用图片URL（imageUrl → thumbnailUrl → 资产封面 兜底）
     */
    public record ReferencedAsset(Long assetItemId,
                                  Long assetId,
                                  String assetType,
                                  String assetName,
                                  String itemType,
                                  String usage,
                                  String imageUrl) {

        public boolean anchor() {
            return USAGE_ANCHOR.equals(usage);
        }

        /** 供提示词指代使用的可读标签，如：角色「小林」（锚定/手绘图） */
        public String label() {
            String typeText = switch (StrUtil.blankToDefault(assetType, "")) {
                case "character" -> "角色";
                case "scene" -> "场景";
                case "prop" -> "道具";
                case "vehicle" -> "载具";
                case "building" -> "建筑";
                case "costume" -> "服装";
                default -> "素材";
            };
            String name = StrUtil.blankToDefault(assetName, "未命名");
            String suffix = anchor() ? "（锚定/手绘图）" : "";
            return typeText + "「" + name + "」" + suffix;
        }
    }

    /**
     * 解析分镜条目关联的资产，按「角色 → 道具 → 场景」顺序返回（与分镜视频提示词的参考图排序约定一致），已去重、已过滤。
     */
    public List<ReferencedAsset> resolveForStoryboardItem(StoryboardItem item) {
        if (item == null) {
            return List.of();
        }

        Set<Long> orderedIds = new LinkedHashSet<>();
        orderedIds.addAll(parseIdArray(item.getCharacterIds()));
        orderedIds.addAll(parseIdArray(item.getPropIds()));
        if (item.getSceneAssetItemId() != null) {
            orderedIds.add(item.getSceneAssetItemId());
        }
        if (orderedIds.isEmpty()) {
            return List.of();
        }

        List<AssetItem> items = assetService.listItemsByIds(orderedIds);
        if (items.isEmpty()) {
            return List.of();
        }
        Map<Long, AssetItem> itemMap = new LinkedHashMap<>();
        items.forEach(it -> itemMap.put(it.getId(), it));

        Set<Long> assetIds = new LinkedHashSet<>();
        items.forEach(it -> {
            if (it.getAssetId() != null) {
                assetIds.add(it.getAssetId());
            }
        });
        Map<Long, Asset> assetMap = new LinkedHashMap<>();
        assetService.listByIds(assetIds).forEach(a -> assetMap.put(a.getId(), a));

        List<ReferencedAsset> result = new ArrayList<>();
        Set<String> seenUrls = new LinkedHashSet<>();
        for (Long id : orderedIds) {
            AssetItem assetItem = itemMap.get(id);
            if (assetItem == null) {
                log.debug("[资产参考解析] 子资产不存在，跳过: {}", id);
                continue;
            }
            Asset asset = assetItem.getAssetId() != null ? assetMap.get(assetItem.getAssetId()) : null;
            String usage = resolveUsage(assetItem, asset);
            if (usage == null || USAGE_SKIP.equals(usage)) {
                continue;
            }
            String url = firstNonBlank(assetItem.getImageUrl(), assetItem.getThumbnailUrl(),
                    asset != null ? asset.getCoverUrl() : null);
            if (StrUtil.isBlank(url)) {
                log.debug("[资产参考解析] 子资产无可用图片，跳过: itemId={}", id);
                continue;
            }
            if (!seenUrls.add(url)) {
                continue;
            }
            result.add(new ReferencedAsset(
                    assetItem.getId(),
                    assetItem.getAssetId(),
                    asset != null ? asset.getType() : null,
                    asset != null ? asset.getName() : assetItem.getName(),
                    assetItem.getItemType(),
                    usage,
                    url));
        }
        return result;
    }

    /**
     * 决定单个子资产的注入用途；返回 null 或 skip 表示不注入。
     */
    private String resolveUsage(AssetItem assetItem, Asset asset) {
        String tag = readUsageTag(assetItem.getProperties());
        if (StrUtil.isNotBlank(tag)) {
            String normalized = tag.trim().toLowerCase();
            switch (normalized) {
                case USAGE_SKIP, "none", "exclude", "off" -> {
                    return USAGE_SKIP;
                }
                case USAGE_ANCHOR, "hand-drawn", "handdrawn", "stylized", "crayon", "sketch" -> {
                    return USAGE_ANCHOR;
                }
                case USAGE_REFERENCE, "ref", "default", "on" -> {
                    return USAGE_REFERENCE;
                }
                default -> {
                    // 未知标签 → 走默认策略
                }
            }
        }

        String type = asset != null ? asset.getType() : null;
        if ("scene".equals(type) || "prop".equals(type)) {
            return USAGE_REFERENCE;
        }
        if ("character".equals(type)) {
            // 真人脸默认不注入；资产侧打 anchor 标签或上传风格化图后才注入
            return looksStylized(assetItem) ? USAGE_ANCHOR : null;
        }
        return null;
    }

    private String readUsageTag(String properties) {
        if (StrUtil.isBlank(properties) || !JSONUtil.isTypeJSONObject(properties)) {
            return null;
        }
        try {
            JSONObject json = JSONUtil.parseObj(properties);
            for (String key : USAGE_KEYS) {
                String value = json.getStr(key);
                if (StrUtil.isNotBlank(value)) {
                    return value;
                }
            }
        } catch (Exception e) {
            log.debug("[资产参考解析] properties 解析失败: {}", e.getMessage());
        }
        return null;
    }

    private boolean looksStylized(AssetItem assetItem) {
        String itemType = StrUtil.nullToEmpty(assetItem.getItemType()).toLowerCase();
        for (String hint : STYLIZED_ITEM_TYPE_HINTS) {
            if (itemType.contains(hint)) {
                return true;
            }
        }
        String properties = assetItem.getProperties();
        if (StrUtil.isBlank(properties) || !JSONUtil.isTypeJSONObject(properties)) {
            return false;
        }
        try {
            JSONObject json = JSONUtil.parseObj(properties);
            if (json.getBool("handDrawn", false) || json.getBool("stylized", false)
                    || json.getBool("anchor", false)) {
                return true;
            }
            String style = json.getStr("style");
            return StrUtil.isNotBlank(style) && style.toLowerCase().contains("crayon");
        } catch (Exception e) {
            return false;
        }
    }

    private List<Long> parseIdArray(String json) {
        if (StrUtil.isBlank(json)) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        try {
            if (JSONUtil.isTypeJSONArray(json)) {
                JSONArray arr = JSONUtil.parseArray(json);
                for (int i = 0; i < arr.size(); i++) {
                    Long id = arr.getLong(i);
                    if (id != null) {
                        ids.add(id);
                    }
                }
            } else {
                // 兼容单值形式，如 "2"
                Long id = Long.valueOf(json.trim());
                ids.add(id);
            }
        } catch (Exception e) {
            log.warn("[资产参考解析] 资产ID列表解析失败: {}", json);
        }
        return ids;
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (StrUtil.isNotBlank(v)) {
                return v;
            }
        }
        return null;
    }
}
