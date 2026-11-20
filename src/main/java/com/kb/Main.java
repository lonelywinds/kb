package com.kb;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import com.kb.cli.ParseCommand;
import com.kb.cli.ChunkCommand;
import com.kb.cli.IngestCommand;
import com.kb.cli.AskCommand;

/**
 * 知识库流水线入口。
 *
 * 子命令（对应执行清单阶段 1→3）：
 *   parse  : docx → 结构化 JSON（段落+层级+图片引用）
 *   chunk  : 结构化 JSON → chunks.jsonl（唯一数据源头）
 *   ingest : chunks.jsonl → embedding → Milvus（幂等，可重跑）
 *   ask    : RAG 问答
 */
@Command(name = "kb", subcommands = {
        ParseCommand.class,
        ChunkCommand.class,
        IngestCommand.class,
        AskCommand.class
}, description = "200万字云文档知识库流水线")
public class Main {
    public static void main(String[] args) {
        int exit = new CommandLine(new Main()).execute(args);
        System.exit(exit);
    }
}
