-- DEV ONLY (profile "dev"): stands in for event-service until it exists (S3).
-- reservation-service owns event_seats (DD-02), so seeding them here writes only our own schema.
-- 1 event, section 'A', rows A-E x seats 1-10 = 50 seats. Rows A-B cost INR 2,500.00, C-E INR 1,500.00.
-- Repeatable migration: re-runs only when this file changes; existing rows (and their status) are kept.
--
-- Event id: 01940000-0000-7000-8000-0000000000e1
-- Seat ids: 01940000-0000-7000-9000-<12 hex digits of row*10 + seat>

-- The SELECT is wrapped in a derived table so MySQL cannot read "ON DUPLICATE" as a join condition.
INSERT INTO event_seats (event_id, seat_id, section_id, row_label, seat_label, price_minor, currency)
SELECT * FROM (
    SELECT UNHEX('019400000000700080000000000000e1')                                   AS event_id,
           UNHEX(CONCAT('01940000000070009000', LPAD(HEX(r.idx * 10 + s.num), 12, '0'))) AS seat_id,
           'A'                                                                        AS section_id,
           r.label                                                                    AS row_label,
           CAST(s.num AS CHAR)                                                        AS seat_label,
           IF(r.idx < 2, 250000, 150000)                                              AS price_minor,
           'INR'                                                                      AS currency
      FROM (SELECT 0 AS idx, 'A' AS label UNION ALL SELECT 1, 'B' UNION ALL SELECT 2, 'C'
            UNION ALL SELECT 3, 'D' UNION ALL SELECT 4, 'E') AS r
     CROSS JOIN (SELECT 1 AS num UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5
                 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9 UNION ALL SELECT 10) AS s
) AS seed
    ON DUPLICATE KEY UPDATE version = event_seats.version;
