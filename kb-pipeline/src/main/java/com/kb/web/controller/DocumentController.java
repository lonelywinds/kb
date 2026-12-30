package com.kb.web.controller;

import com.kb.pipeline.DocVersionService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 知识库文档视图 API（页面主列表）。
 *
 * GET /api/documents 一逻辑文档一行：台账当前版（名称/状态/版本）+ 台账外终态
 * 遗留文档合并为 v1。与 /api/files（MinIO 对象枚举，存档视角）区分——本接口是
 * 管道视角（状态机 + 版本），删除/预览操作以 fileId 关联 MinIO 侧。
 */
@RestController
@RequestMapping("/api/documents")
@RequiredArgsConstructor
public class DocumentController {

    private final DocVersionService versionService;

    @GetMapping
    public List<DocVersionService.DocumentView> list() {
        return versionService.listDocuments();
    }
}
