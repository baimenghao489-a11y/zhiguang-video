package com.stonewu.fusion.service.ai.reverse;

import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.CheckReport;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.Issue;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.ShotCheck;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 真实分镜上的检查器探针。
 * <p>
 * 用于上线新规则后确认「不会对现有分镜刷屏式误报」。默认不执行，
 * 需要用 {@code -Dprobe.check=true} 显式开启，因为它依赖本地数据库。
 * <p>
 * 只打印不校验，判定由人看输出决定：规则是启发式的，机器断言只能证明「没崩」，
 * 证明不了「报得准」。
 */
@SpringBootTest
@EnabledIfSystemProperty(named = "probe.check", matches = "true")
class StoryboardCheckRealDataProbe {

    /** 项目 8 含 23 个镜头，覆盖面最广，作为探针样本。 */
    private static final Long SAMPLE_STORYBOARD_ID = 8L;

    @Autowired
    private StoryboardCompletenessChecker checker;

    @Test
    void dumpRealStoryboardReport() throws Exception {
        CheckReport report = checker.checkStoryboard(SAMPLE_STORYBOARD_ID);
        StringBuilder sb = new StringBuilder();
        sb.append("==== 分镜 ").append(SAMPLE_STORYBOARD_ID).append(" 检查报告 ====\n");
        for (ShotCheck shot : report.shots()) {
            if (shot.issues() == null || shot.issues().isEmpty()) {
                continue;
            }
            sb.append("-- 镜 ").append(shot.shotNumber()).append(" | ").append(shot.summary()).append('\n');
            for (Issue issue : shot.issues()) {
                sb.append("   [").append(issue.severity()).append("] ").append(issue.field())
                        .append(" | ").append(issue.message())
                        .append(" || ").append(issue.suggestion()).append('\n');
            }
        }
        for (Issue issue : report.globalIssues()) {
            sb.append("-- 全局 [").append(issue.severity()).append("] ").append(issue.message()).append('\n');
        }
        sb.append("汇总: 镜头=").append(report.totalShots())
                .append(" 通过=").append(report.passShots())
                .append(" error=").append(report.errorCount())
                .append(" warn=").append(report.warnCount())
                .append(" info=").append(report.infoCount()).append('\n');

        // 直接写 UTF-8 文件：控制台编码在 Windows 上不可控，会把手写日志变成乱码
        java.nio.file.Path out = java.nio.file.Path.of("target", "probe-report.txt");
        java.nio.file.Files.writeString(out, sb.toString(), java.nio.charset.StandardCharsets.UTF_8);
        System.out.println("report written to " + out.toAbsolutePath());
    }
}
