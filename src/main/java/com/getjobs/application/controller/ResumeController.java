package com.getjobs.application.controller;

import com.getjobs.application.service.ResumeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

/**
 * 定制简历生成接口（按 JD 生成 PDF 简历）。
 */
@Slf4j
@RestController
@RequestMapping("/api/resume")
@RequiredArgsConstructor
public class ResumeController {

    private final ResumeService resumeService;

    /**
     * 生成定制简历。
     * 例：POST /api/resume/generate?jobName=网络工程师&company=xxx&platform=yupao&jd=...
     */
    @PostMapping("/generate")
    public ResponseEntity<Map<String, Object>> generate(
            @RequestParam(required = false) String platform,
            @RequestParam String jobName,
            @RequestParam(required = false) String company,
            @RequestParam(required = false) String jd) {
        ResumeService.ResumeResult r = resumeService.generate(platform, jobName, company, jd);
        Map<String, Object> resp = new HashMap<>();
        resp.put("success", r.success());
        resp.put("path", r.path());
        resp.put("fileName", r.fileName());
        resp.put("message", r.message());
        return ResponseEntity.ok(resp);
    }
}
