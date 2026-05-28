CREATE TABLE IF NOT EXISTS `ai_conversation` (
  `id` varchar(64) NOT NULL,
  `user_id` bigint NOT NULL,
  `title` varchar(100) DEFAULT NULL,
  `summary` text,
  `status` tinyint NOT NULL DEFAULT 1,
  `message_count` int NOT NULL DEFAULT 0,
  `last_message_at` datetime DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_ai_conv_user_status_update` (`user_id`, `status`, `update_time`),
  KEY `idx_ai_conv_user_last_message` (`user_id`, `last_message_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `ai_message` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `conversation_id` varchar(64) NOT NULL,
  `user_id` bigint NOT NULL,
  `message_role` varchar(20) NOT NULL,
  `content` text NOT NULL,
  `tool_name` varchar(64) DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_ai_msg_conversation_time` (`conversation_id`, `create_time`, `id`),
  KEY `idx_ai_msg_user_time` (`user_id`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
