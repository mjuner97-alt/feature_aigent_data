package com.agentscopea2a.v2.controller;

import com.agentscopea2a.v2.auth.service.AdminRoleService;
import com.agentscopea2a.v2.dimension.ResidualStripConfigRepository;
import lombok.Data;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 残留门通用排除词管理接口（2026/12/02 第四 Tab 前端化）。
 *
 * <ul>
 *   <li>GET  /v2/dimension/residual-strip-words          - 当前排除词列表</li>
 *   <li>POST /v2/dimension/residual-strip-words          - 保存（仅管理员），落库 + 立即失效 TTL 快照</li>
 *   <li>POST /v2/dimension/residual-strip-words/reload   - 立即失效 TTL 快照</li>
 * </ul>
 *
 * <p>排除词在残留门 ResidualChecker 检查时无条件视为已消纳（不要求任何维度键出场），
 * 空列表 = 行为与未配置一致。保存后 ShapeExtractor 下一次读库即生效。
 */
@RestController
@RequestMapping("/v2/dimension/residual-strip-words")
@CrossOrigin(origins = "*", maxAge = 3600)
public class ResidualStripWordsController {

    private static final int MAX_WORD_COUNT = 200;

    private final ResidualStripConfigRepository repository;
    private final AdminRoleService adminRoleService;

    public ResidualStripWordsController(ResidualStripConfigRepository repository,
                                        AdminRoleService adminRoleService) {
        this.repository = repository;
        this.adminRoleService = adminRoleService;
    }

    @GetMapping
    public StripWordsResponse get() {
        StripWordsResponse resp = new StripWordsResponse();
        resp.setWords(repository.loadStripWords());
        return resp;
    }

    @PostMapping
    public ResponseEntity<StripWordsResponse> save(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @RequestBody StripWordsRequest body) {
        requireAdmin(userId);
        List<String> words = parseWords(body);
        String csv = String.join(",", words);
        if (!repository.saveStripWords(csv)) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "保存失败（写库异常）");
        }
        StripWordsResponse resp = new StripWordsResponse();
        resp.setWords(List.copyOf(words));
        return ResponseEntity.ok(resp);
    }

    @PostMapping("/reload")
    public ResponseEntity<Void> reload(
            @RequestHeader(value = "X-User-Id", required = false) String userId) {
        requireAdmin(userId);
        repository.invalidateCache();
        return ResponseEntity.ok().build();
    }

    /** 非空 + trim + 去重保序 + 长度 ≥2 ≤64 + 总数上限。 */
    private List<String> parseWords(StripWordsRequest body) {
        if (body == null || body.getWords() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "words 列表不能为空");
        }
        LinkedHashSet<String> words = new LinkedHashSet<>();
        for (String raw : body.getWords()) {
            if (raw == null) continue;
            String w = raw.trim();
            if (w.isEmpty()) continue;
            if (w.contains(",")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "排除词不能包含逗号: " + w);
            }
            if (w.length() < 2) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "排除词至少 2 个字: " + w);
            }
            if (w.length() > 64) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "排除词过长（≤64 字）: " + w);
            }
            words.add(w);
        }
        if (words.size() > MAX_WORD_COUNT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "排除词最多 " + MAX_WORD_COUNT + " 个");
        }
        return new ArrayList<>(words);
    }

    private void requireAdmin(String userId) {
        if (!adminRoleService.isAdminUserId(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅管理员可编辑残留门通用排除词");
        }
    }

    @Data
    public static class StripWordsRequest {
        private List<String> words;
    }

    @Data
    public static class StripWordsResponse {
        private List<String> words;
    }
}
