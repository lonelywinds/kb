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
