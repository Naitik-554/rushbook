#!/bin/bash
# Creates the auth-service schema and a user that can touch only that schema (design doc §10).
# Runs once, when the MySQL data volume is empty. Credentials come from the container env.
set -euo pipefail

mysql -uroot -p"${MYSQL_ROOT_PASSWORD}" <<SQL
CREATE DATABASE IF NOT EXISTS rb_auth CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER IF NOT EXISTS '${RB_AUTH_DB_USER}'@'%' IDENTIFIED BY '${RB_AUTH_DB_PASSWORD}';
GRANT ALL PRIVILEGES ON rb_auth.* TO '${RB_AUTH_DB_USER}'@'%';
SQL
