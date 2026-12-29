-- kb 图级摄取管道状态机（设计见 docs/图级摄取管道设计.md 第四章）
-- 应用启动时由 spring.sql.init 执行；IF NOT EXISTS 幂等，表结构此处全权管理（jpa ddl-auto=none）

CREATE TABLE IF NOT EXISTS kb_document (
  file_id       VARCHAR(128) PRIMARY KEY,
  filename      VARCHAR(256),
  status        VARCHAR(16)  NOT NULL,           -- pending → ingesting → ready / degraded / failed
  total_images  INT          NOT NULL DEFAULT 0,
  done_images   INT          NOT NULL DEFAULT 0,
  failed_images INT          NOT NULL DEFAULT 0, -- 含 failed_final；完成判定与 fail-ratio 直接读
  created_at    DATETIME     NOT NULL,
  updated_at    DATETIME     NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS kb_image (
  id           BIGINT       PRIMARY KEY AUTO_INCREMENT,
  file_id      VARCHAR(128) NOT NULL,
  image_key    VARCHAR(256) NOT NULL,           -- images/img_00123_image124.png（= DocNode.imagePath）
  status       VARCHAR(16)  NOT NULL,           -- pending / running / failed / done / failed_final
  fail_count   INT          NOT NULL DEFAULT 0, -- 达 3 → failed_final（终态）
  vl_desc      TEXT         NULL,               -- VL 描述；NULL 亦为合法结论（内容无语义）。
                                                -- 列名避 MySQL 保留字 DESC（ORDER BY desc 撞词）
  error        VARCHAR(512) NULL,               -- 终态失败原因：invalid image bytes / decode rejected / ...
  worker_token VARCHAR(64)  NULL,               -- 原子认领标记（多实例扩展用）
  updated_at   DATETIME     NOT NULL,
  UNIQUE KEY uk_file_img (file_id, image_key),
  KEY idx_pull  (status, fail_count),           -- 定时任务拉取
  KEY idx_stale (status, updated_at),           -- running 超时回炉
  KEY idx_doc   (file_id, status)               -- 完成判定聚合 / 阶段B取描述
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 目录自动上传账本（D1）：sha256 内容级去重——同内容文件（改名/重拷）只入一次库。
-- 只记成功上传；失败不记账，下一轮扫描自动重试。
-- 版本机制（V1）后去重口径切至 kb_doc_version（见下表）；本表保留作上传审计。
CREATE TABLE IF NOT EXISTS kb_auto_ingest (
  sha256      CHAR(64)     PRIMARY KEY,
  file_name   VARCHAR(256) NOT NULL,
  file_id     VARCHAR(128) NULL,               -- 上传后 MinIO 对象名（= kb_document.file_id）
  uploaded_at DATETIME     NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 文档版本台账（V1 版本机制）：doc_key（规范化文件名）= 逻辑文档身份，
-- 一行 = 一个逻辑文档的当前生效版本。变更（同名不同 sha）→ version+1 换 file_id；
-- 旧版清理由 DocIngestService.markIngested 自查台账触发（先入后删，失败场景旧版保底）。
-- version 兼作将来问答缓存的失效钥匙（文档集指纹 = 台账聚合）。
CREATE TABLE IF NOT EXISTS kb_doc_version (
  doc_key    VARCHAR(256) PRIMARY KEY,         -- normalize(filename)：trim + lowercase
  version    INT         NOT NULL DEFAULT 1,   -- 当前生效版本号（1 起）
  file_id    VARCHAR(128) NOT NULL,            -- 当前版本的 kb_document.file_id（= MinIO 对象名）
  sha256     CHAR(64)    NULL,                 -- 当前版本内容指纹（变更检测快查；NULL=手工上传未算）
  updated_at DATETIME    NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 问答缓存（新鲜度优先）：question_hash 精确命中 + 双重失效——
-- doc_fp 文档集指纹（台账聚合+kb_document 终态行聚合，任何入库/变更/删除都变）
-- 与 expires_at TTL 任一不满足即 miss 重算。refused 拒答同样缓存（省检索链）。
-- 过期/失效行不主动清（同 key put 覆盖；个人库量级小无堆积之虞）。
CREATE TABLE IF NOT EXISTS kb_answer_cache (
  question_hash CHAR(64)    PRIMARY KEY,       -- sha256(normalize(question))
  question      VARCHAR(1024) NOT NULL,
  answer        TEXT        NOT NULL,
  sources_json  TEXT        NOT NULL,          -- SearchHit[] JSON（与回答引用严格一致）
  refused       TINYINT     NOT NULL DEFAULT 0,
  doc_fp        CHAR(64)    NOT NULL,          -- 写入时文档集指纹（比对失效）
  created_at    DATETIME    NOT NULL,
  expires_at    DATETIME    NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
