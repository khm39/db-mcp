-- SQLite has no comments and no type names, so the CREATE statements say everything.
CREATE TABLE agent (id INTEGER PRIMARY KEY, name TEXT NOT NULL);
CREATE TABLE ticket (id INTEGER PRIMARY KEY, title TEXT NOT NULL, sev TEXT NOT NULL CHECK (sev IN ('low', 'normal', 'high', 'blocker')),
  agent_id INTEGER REFERENCES agent(id), opened TEXT NOT NULL, closed TEXT);
CREATE VIEW stale_ticket AS SELECT * FROM ticket WHERE closed IS NULL AND opened < '2026-11-01';
INSERT INTO agent VALUES (1, 'Mori'), (2, 'Noda'), (3, 'Oda');
INSERT INTO ticket WITH RECURSIVE g(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM g WHERE n < 300)
  SELECT n, 'Ticket ' || n, CASE n % 3 WHEN 0 THEN 'low' WHEN 1 THEN 'normal' ELSE 'high' END, 1 + n % 3, date('2026-02-01', '+' || n || ' days'),
  CASE WHEN n % 4 <> 0 THEN date('2026-02-05', '+' || n || ' days') END FROM g;
