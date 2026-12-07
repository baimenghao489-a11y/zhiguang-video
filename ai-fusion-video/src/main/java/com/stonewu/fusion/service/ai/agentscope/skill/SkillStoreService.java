package com.stonewu.fusion.service.ai.agentscope.skill;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.entity.ai.SkillStore;
import com.stonewu.fusion.mapper.ai.SkillStoreMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@Slf4j
@Service
@RequiredArgsConstructor
public class SkillStoreService {

    private final SkillStoreMapper skillStoreMapper;
    private final AgentSkillImportService skillImportService;
    private final AgentUserSkillService userSkillService;

    @Value("${app.skill-store.local-dir:}")
    private String localSkillDir;

    @Value("${app.skill-store.cache-dir:${user.dir}/data/skill-store-cache}")
    private String cacheDir;

    public List<SkillStore> list(String category, String keyword) {
        LambdaQueryWrapper<SkillStore> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(SkillStore::getStatus, 1);
        if (category != null && !category.isBlank()) {
            wrapper.eq(SkillStore::getCategory, category);
        }
        if (keyword != null && !keyword.isBlank()) {
            String kw = "%" + keyword + "%";
            wrapper.and(w -> w.like(SkillStore::getDisplayName, kw)
                    .or().like(SkillStore::getDescription, kw)
                    .or().like(SkillStore::getTags, kw));
        }
        wrapper.orderByAsc(SkillStore::getSortOrder).orderByDesc(SkillStore::getId);
        return skillStoreMapper.selectList(wrapper);
    }

    public List<String> categories() {
        return skillStoreMapper.selectList(
                new LambdaQueryWrapper<SkillStore>()
                        .eq(SkillStore::getStatus, 1)
                        .select(SkillStore::getCategory)
                        .isNotNull(SkillStore::getCategory)
        ).stream()
                .map(SkillStore::getCategory)
                .filter(c -> c != null && !c.isBlank())
                .distinct()
                .sorted()
                .toList();
    }

    public SkillStore get(String skillId) {
        SkillStore skill = skillStoreMapper.selectOne(
                new LambdaQueryWrapper<SkillStore>()
                        .eq(SkillStore::getSkillId, skillId)
                        .eq(SkillStore::getStatus, 1)
                        .last("LIMIT 1")
        );
        if (skill == null) {
            throw new BusinessException(404, "Skill 不存在或已下架");
        }
        return skill;
    }

    public boolean isInstalled(long userId, String skillId) {
        SkillStore skill = get(skillId);
        return userSkillService.exists(userId, skill.getName());
    }

    public AgentSkillImportService.ImportPreview preview(long userId, String skillId) {
        SkillStore skill = get(skillId);
        PreparedSkillPackage pkg = fetchSkillPackage(skill);
        List<MultipartFile> files = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        for (Map.Entry<String, byte[]> entry : pkg.files().entrySet()) {
            String path = pkg.rootDir() != null ? pkg.rootDir() + "/" + entry.getKey() : entry.getKey();
            files.add(new InMemoryMultipartFile(path, entry.getValue()));
            paths.add(path);
        }
        return skillImportService.preview(userId, files, paths);
    }

    public AgentSkillImportService.ImportResult install(long userId, String skillId, String displayName) {
        SkillStore skill = get(skillId);
        if (userSkillService.exists(userId, skill.getName())) {
            throw new BusinessException("该 Skill 已安装");
        }
        PreparedSkillPackage pkg = fetchSkillPackage(skill);
        List<MultipartFile> files = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        for (Map.Entry<String, byte[]> entry : pkg.files().entrySet()) {
            String path = pkg.rootDir() != null ? pkg.rootDir() + "/" + entry.getKey() : entry.getKey();
            files.add(new InMemoryMultipartFile(path, entry.getValue()));
            paths.add(path);
        }
        AgentSkillImportService.ImportPreview preview = skillImportService.preview(userId, files, paths);
        if (!preview.errors().isEmpty()) {
            throw new BusinessException("Skill 校验失败：" + String.join("；", preview.errors()));
        }
        if (preview.skills().isEmpty()) {
            throw new BusinessException("未找到可导入的 Skill");
        }
        AgentSkillImportService.ImportCandidate candidate = preview.skills().getFirst();
        if (!candidate.valid()) {
            throw new BusinessException("Skill 无效：" + String.join("；", candidate.errors()));
        }
        String effectiveDisplayName = (displayName != null && !displayName.isBlank())
                ? displayName
                : (skill.getDisplayName() != null ? skill.getDisplayName() : candidate.suggestedDisplayName());
        List<AgentSkillImportService.ImportSelection> selections = List.of(
                new AgentSkillImportService.ImportSelection(
                        candidate.rootPath(),
                        effectiveDisplayName,
                        AgentSkillImportService.ImportAction.CREATE
                )
        );
        return skillImportService.importSkills(userId, files, paths, selections);
    }

    private PreparedSkillPackage fetchSkillPackage(SkillStore skill) {
        return switch (skill.getSourceType().toUpperCase()) {
            case "LOCAL" -> fetchLocal(skill);
            case "HTTP_ZIP", "GITHUB" -> fetchZip(skill);
            default -> throw new BusinessException("不支持的 Skill 来源类型：" + skill.getSourceType());
        };
    }

    private PreparedSkillPackage fetchLocal(SkillStore skill) {
        String baseDir = localSkillDir;
        if (baseDir == null || baseDir.isBlank()) {
            throw new BusinessException("未配置本地 Skill 目录");
        }
        Path skillPath = Paths.get(baseDir, skill.getSourceUrl());
        if (!Files.isDirectory(skillPath)) {
            throw new BusinessException("本地 Skill 目录不存在：" + skill.getSourceUrl());
        }
        Map<String, byte[]> files = new LinkedHashMap<>();
        String skillName = skillPath.getFileName().toString();
        try (var stream = Files.walk(skillPath)) {
            stream.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> p.toString()))
                    .forEach(p -> {
                        String relative = skillPath.relativize(p).toString().replace('\\', '/');
                        try {
                            files.put(relative, Files.readAllBytes(p));
                        } catch (IOException e) {
                            log.warn("读取 Skill 文件失败：{}", p, e);
                        }
                    });
        } catch (IOException e) {
            throw new BusinessException("读取本地 Skill 失败：" + e.getMessage());
        }
        return new PreparedSkillPackage(skillName, files);
    }

    private PreparedSkillPackage fetchZip(SkillStore skill) {
        Path cacheFile = cacheZipPath(skill);
        byte[] zipBytes;
        if (Files.exists(cacheFile)) {
            try {
                zipBytes = Files.readAllBytes(cacheFile);
            } catch (IOException e) {
                zipBytes = downloadAndCache(skill, cacheFile);
            }
        } else {
            zipBytes = downloadAndCache(skill, cacheFile);
        }
        Map<String, byte[]> files = new LinkedHashMap<>();
        String rootDir = null;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String path = entry.getName().replace('\\', '/');
                if (path.contains("__MACOSX") || path.contains(".DS_Store")) continue;
                if (skill.getSubPath() != null && !skill.getSubPath().isBlank()) {
                    String prefix = skill.getSubPath().replace('\\', '/');
                    if (!prefix.endsWith("/")) prefix = prefix + "/";
                    int firstSlash = path.indexOf('/');
                    String topDir = firstSlash > 0 ? path.substring(0, firstSlash) : "";
                    String fullPrefix = topDir + "/" + prefix;
                    if (path.startsWith(fullPrefix)) {
                        String relative = path.substring(fullPrefix.length());
                        files.put(relative, readEntryBytes(zis, entry));
                        if (rootDir == null) rootDir = topDir + "_" + skill.getSkillId();
                    }
                } else {
                    files.put(path, readEntryBytes(zis, entry));
                    if (rootDir == null) {
                        int firstSlash = path.indexOf('/');
                        if (firstSlash > 0) rootDir = path.substring(0, firstSlash);
                    }
                }
            }
        } catch (IOException e) {
            throw new BusinessException("解压 Skill 包失败：" + e.getMessage());
        }
        if (files.isEmpty()) {
            throw new BusinessException("Skill 包中没有文件");
        }
        return new PreparedSkillPackage(rootDir, files);
    }

    private byte[] downloadAndCache(SkillStore skill, Path cacheFile) {
        try {
            Files.createDirectories(cacheFile.getParent());
        } catch (IOException e) {
            log.warn("创建缓存目录失败", e);
        }
        byte[] data = downloadFile(skill.getSourceUrl());
        try {
            Files.write(cacheFile, data);
        } catch (IOException e) {
            log.warn("缓存 Skill 失败", e);
        }
        return data;
    }

    private byte[] downloadFile(String url) {
        try {
            java.net.URL u = new java.net.URL(url);
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "ai-fusion-video/1.0");
            try (InputStream is = conn.getInputStream();
                 ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int read;
                while ((read = is.read(buf)) != -1) {
                    baos.write(buf, 0, read);
                }
                return baos.toByteArray();
            }
        } catch (IOException e) {
            throw new BusinessException("下载 Skill 失败：" + e.getMessage());
        }
    }

    private byte[] readEntryBytes(ZipInputStream zis, ZipEntry entry) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int read;
        while ((read = zis.read(buf)) != -1) {
            baos.write(buf, 0, read);
        }
        return baos.toByteArray();
    }

    private Path cacheZipPath(SkillStore skill) {
        return Paths.get(cacheDir, skill.getSkillId() + ".zip");
    }

    @PostConstruct
    public void initFromLocalDir() {
        if (localSkillDir == null || localSkillDir.isBlank()) return;
        try {
            Long count = skillStoreMapper.selectCount(new LambdaQueryWrapper<SkillStore>().eq(SkillStore::getStatus, 1));
            if (count != null && count > 0) {
                log.info("Skill 商店已有 {} 个技能，跳过本地初始化", count);
                return;
            }
            File dir = new File(localSkillDir);
            if (!dir.isDirectory()) {
                log.info("本地 Skill 目录不存在：{}", localSkillDir);
                return;
            }
            log.info("开始从本地目录 {} 初始化 Skill 商店...", localSkillDir);
            autoImportLocalSkills(dir);
        } catch (Exception e) {
            log.warn("初始化 Skill 商店失败", e);
        }
    }

    private void autoImportLocalSkills(File baseDir) {
        File[] subdirs = baseDir.listFiles(File::isDirectory);
        if (subdirs == null) return;
        int imported = 0;
        for (File subdir : subdirs) {
            if (subdir.getName().startsWith("_") || subdir.getName().startsWith(".")) continue;
            File skillMd = findSkillMd(subdir);
            File skillDir = subdir;
            if (skillMd == null) {
                File[] inner = subdir.listFiles(File::isDirectory);
                if (inner != null) {
                    for (File in : inner) {
                        File innerMd = findSkillMd(in);
                        if (innerMd != null) {
                            skillMd = innerMd;
                            skillDir = in;
                            break;
                        }
                    }
                }
                if (skillMd == null) continue;
            }
            String skillId = skillDir.getName().toLowerCase().replace('_', '-');
            Long existing = skillStoreMapper.selectCount(
                    new LambdaQueryWrapper<SkillStore>().eq(SkillStore::getSkillId, skillId));
            if (existing != null && existing > 0) continue;
            SkillMeta meta = parseSkillMeta(skillMd);
            if (meta == null || meta.name() == null) continue;
            String display = skillId;
            String desc = "来自本地 Skill 仓库";
            if (meta.description() != null && !meta.description().isBlank()) {
                desc = meta.description();
            }
            SkillStore skill = SkillStore.builder()
                    .skillId(skillId)
                    .name(meta.name())
                    .displayName(display)
                    .description(desc)
                    .category(categorize(skillId, meta.description()))
                    .tags(null)
                    .icon(inferIcon(skillId, meta.description()))
                    .author("community")
                    .version("1.0.0")
                    .sourceType("LOCAL")
                    .sourceUrl(skillDir.getAbsolutePath().replace(baseDir.getAbsolutePath() + File.separator, "").replace('\\', '/'))
                    .subPath(null)
                    .hasScripts(new File(skillDir, "scripts").isDirectory())
                    .hasReferences(new File(skillDir, "references").isDirectory())
                    .hasAssets(new File(skillDir, "assets").isDirectory())
                    .status(1)
                    .sortOrder(0)
                    .build();
            try {
                skillStoreMapper.insert(skill);
                imported++;
            } catch (Exception e) {
                log.warn("初始化 Skill 失败：{}", skillId, e);
            }
        }
        log.info("Skill 商店初始化完成，新增 {} 个技能", imported);
    }

    private File findSkillMd(File dir) {
        File f = new File(dir, "SKILL.md");
        return f.isFile() ? f : null;
    }

    private SkillMeta parseSkillMeta(File skillMd) {
        try {
            String content = Files.readString(skillMd.toPath());
            if (!content.startsWith("---")) return null;
            int end = content.indexOf("\n---", 3);
            if (end < 0) return null;
            String yaml = content.substring(3, end).trim();
            String name = null;
            String description = null;
            for (String line : yaml.split("\n")) {
                line = line.trim();
                if (line.startsWith("name:")) {
                    name = line.substring(5).trim().replaceAll("^['\"]|['\"]$", "");
                } else if (line.startsWith("description:")) {
                    description = line.substring(12).trim().replaceAll("^['\"]|['\"]$", "");
                }
            }
            return new SkillMeta(name, description);
        } catch (IOException e) {
            return null;
        }
    }

    private String categorize(String skillId, String description) {
        String lower = (skillId + " " + (description != null ? description : "")).toLowerCase();
        if (lower.contains("视频") || lower.contains("video") || lower.contains("分镜") || lower.contains("storyboard")) {
            return "视频创作";
        }
        if (lower.contains("小红书") || lower.contains("文案") || lower.contains("电商") || lower.contains("copy") || lower.contains("运营") || lower.contains("公众号") || lower.contains("xhs") || lower.contains("wechat")) {
            return "内容运营";
        }
        if (lower.contains("ppt") || lower.contains("pdf") || lower.contains("图标") || lower.contains("icon") || lower.contains("工具") || lower.contains("处理")) {
            return "辅助工具";
        }
        if (lower.contains("金融") || lower.contains("股票") || lower.contains("stock") || lower.contains("财务")) {
            return "金融财经";
        }
        if (lower.contains("写作") || lower.contains("文章") || lower.contains("writing") || lower.contains("创作")) {
            return "内容创作";
        }
        if (lower.contains("agent") || lower.contains("智能体") || lower.contains("多智能体") || lower.contains("multi-agent")) {
            return "智能体协作";
        }
        return "其他";
    }

    private String inferIcon(String skillId, String description) {
        String lower = (skillId + " " + (description != null ? description : "")).toLowerCase();
        if (lower.contains("视频") || lower.contains("video")) return "🎬";
        if (lower.contains("ppt")) return "📊";
        if (lower.contains("pdf")) return "📄";
        if (lower.contains("图像") || lower.contains("图片") || lower.contains("image") || lower.contains("画") || lower.contains("icon")) return "🎨";
        if (lower.contains("写作") || lower.contains("文案") || lower.contains("文章")) return "✍️";
        if (lower.contains("金融") || lower.contains("股票")) return "📈";
        if (lower.contains("小红书") || lower.contains("运营")) return "📱";
        if (lower.contains("agent") || lower.contains("智能体")) return "🤖";
        if (lower.contains("音乐") || lower.contains("音频") || lower.contains("tts")) return "🎵";
        return "📦";
    }

    private record PreparedSkillPackage(String rootDir, Map<String, byte[]> files) {}
    private record SkillMeta(String name, String description) {}

    private static class InMemoryMultipartFile implements MultipartFile {
        private final String name;
        private final byte[] content;

        InMemoryMultipartFile(String name, byte[] content) {
            this.name = name;
            this.content = content;
        }

        @Override public String getName() { return name; }
        @Override public String getOriginalFilename() { return name; }
        @Override public String getContentType() { return "application/octet-stream"; }
        @Override public boolean isEmpty() { return content.length == 0; }
        @Override public long getSize() { return content.length; }
        @Override public byte[] getBytes() { return content; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(content); }
        @Override public void transferTo(File dest) throws IOException {
            Files.write(dest.toPath(), content);
        }
    }
}
