#!/bin/bash
# Creates the reservation-service schema and a user that can touch only that schema
# (design doc §10: one schema per service, each service's DB user granted only its own schema).
# Runs once, when the MySQL data volume is empty. Credentials come from the container env.
set -euo pipefail

mysql -uroot -p"${MYSQL_ROOT_PASSWORD}" <<SQL
CREATE DATABASE IF NOT EXISTS rb_reservation CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER IF NOT EXISTS '${RB_RESERVATION_DB_USER}'@'%' IDENTIFIED BY '${RB_RESERVATION_DB_PASSWORD}';
GRANT ALL PRIVILEGES ON rb_reservation.* TO '${RB_RESERVATION_DB_USER}'@'%';
SQL
