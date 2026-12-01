-- Month-scoped salary component snapshots.
-- NULL period values intentionally identify legacy components; the application keeps
-- their historical continuous effective_from/effective_to behavior.
ALTER TABLE salary_components
    ADD COLUMN IF NOT EXISTS period_year INTEGER,
    ADD COLUMN IF NOT EXISTS period_month INTEGER,
    ADD COLUMN IF NOT EXISTS source_component_id UUID,
    ADD COLUMN IF NOT EXISTS renew BOOLEAN NOT NULL DEFAULT FALSE;

CREATE UNIQUE INDEX IF NOT EXISTS salary_components_source_period_uidx
    ON salary_components(source_component_id, period_year, period_month)
    WHERE source_component_id IS NOT NULL
      AND period_year IS NOT NULL
      AND period_month IS NOT NULL;
