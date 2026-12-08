package com.myzhgjb.refund.approval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 审批门禁台账（append-only，落 approvals.json）。
 *
 * <p>审批进度本身在退款单的检查点里，这里保存的是每一级决策的独立流水。
 * 为什么两份都要？因为「重启后单据卡在待审批、但审批记录丢了」是审批流最典型的死锁，
 * 单靠任务快照一旦快照写坏就无从查证；决策流水独立落盘可以做交叉核对。</p>
 */
@Service
public class ApprovalJournal {

    public record Decision(String returnNo, int level, String role, String operator,
                           String decision, String comment, String at) {
    }

    private final Path storePath;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<Decision> decisions = new CopyOnWriteArrayList<>();

    public ApprovalJournal(@Value("${app.data-dir:./data}") String dataDir) {
        this.storePath = Path.of(dataDir, "approvals", "decisions.json");
        load();
    }

    public void load() {
        if (!Files.exists(storePath)) {
            return;
        }
        try {
            List<Map<String, Object>> list = mapper.readValue(storePath.toFile(),
                    new TypeReference<List<Map<String, Object>>>() {
                    });
            for (Map<String, Object> m : list) {
                decisions.add(new Decision(str(m.get("returnNo")),
                        m.get("level") == null ? 0 : ((Number) m.get("level")).intValue(),
                        str(m.get("role")), str(m.get("operator")),
                        str(m.get("decision")), str(m.get("comment")), str(m.get("at"))));
            }
        } catch (IOException e) {
            System.err.println("[审批] 决策流水加载失败: " + e.getMessage());
        }
    }

    public Decision append(String returnNo, int level, String role, String operator,
                           String decision, String comment) {
        Decision d = new Decision(returnNo, level, role, operator, decision, comment,
                java.time.Instant.now().toString());
        decisions.add(d);
        persist();
        return d;
    }

    public List<Map<String, Object>> view(String returnNo) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Decision d : decisions) {
            if (returnNo != null && !returnNo.equals(d.returnNo())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("returnNo", d.returnNo());
            m.put("level", d.level());
            m.put("role", d.role());
            m.put("operator", d.operator());
            m.put("decision", d.decision());
            m.put("comment", d.comment());
            m.put("at", d.at());
            list.add(m);
        }
        return list;
    }

    public int size() {
        return decisions.size();
    }

    public long countOf(String returnNo, String decision) {
        return decisions.stream()
                .filter(d -> d.returnNo().equals(returnNo) && decision.equals(d.decision()))
                .count();
    }

    public void clear() {
        decisions.clear();
        try {
            Files.deleteIfExists(storePath);
        } catch (IOException ignore) {
            // 演示重置忽略
        }
    }

    private void persist() {
        try {
            Files.createDirectories(storePath.getParent());
            List<Map<String, Object>> list = new ArrayList<>();
            for (Decision d : decisions) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("returnNo", d.returnNo());
                m.put("level", d.level());
                m.put("role", d.role());
                m.put("operator", d.operator());
                m.put("decision", d.decision());
                m.put("comment", d.comment());
                m.put("at", d.at());
                list.add(m);
            }
            mapper.writerWithDefaultPrettyPrinter().writeValue(storePath.toFile(), list);
        } catch (IOException e) {
            throw new IllegalStateException("审批决策流水写入失败", e);
        }
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}
