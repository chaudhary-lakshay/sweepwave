-- Run locally with Perfetto trace_processor_shell -q docs/render-timing.sql TRACE
-- These slices may overlap. They are not additive or a measure of photon latency.
WITH stages AS (
    SELECT
        CASE
            WHEN t.name = 'RenderThread' AND s.name GLOB 'Drawing *' THEN 'RenderThread draw'
            WHEN t.name = 'GPU completion' AND s.name GLOB 'waiting for GPU completion*' THEN 'GPU wait'
            WHEN t.tid = p.pid AND s.name = 'draw' THEN 'Main draw'
        END AS stage,
        s.dur / 1000000.0 AS ms
    FROM slice AS s
    JOIN thread_track AS track ON track.id = s.track_id
    JOIN thread AS t USING (utid)
    JOIN process AS p USING (upid)
    WHERE p.name = 'dev.sweepwave.demo.benchmark' AND s.dur > 0
)
SELECT stage, COUNT(*) AS observations, ROUND(AVG(ms), 2) AS mean_ms,
       ROUND(MAX(ms), 2) AS max_ms
FROM stages
WHERE stage IS NOT NULL
GROUP BY stage
ORDER BY stage;
