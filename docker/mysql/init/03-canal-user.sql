-- Canal 专用账号：只需要读取 binlog 的最小权限
-- REPLICATION SLAVE / CLIENT 用于伪装成从库拉 binlog；SELECT 用于拉表结构元数据（tsdb）
CREATE USER IF NOT EXISTS 'canal'@'%' IDENTIFIED WITH mysql_native_password BY 'canal';
GRANT SELECT, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'canal'@'%';
FLUSH PRIVILEGES;
