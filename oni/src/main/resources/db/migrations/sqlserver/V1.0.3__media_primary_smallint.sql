-- V1.0.0 created Media.PrimaryMedia as bit, but MediaEntity maps it as smallint, so
-- Hibernate's schema validation stopped oni from starting on databases V1.0.0 created.
-- Legacy VARS databases that Flyway baselined may already have smallint; those are left alone.
-- Existing values (0, 1 and NULL) are kept.
DECLARE @media INT = OBJECT_ID('Media');

IF NOT EXISTS (
    SELECT 1 FROM sys.columns
    WHERE object_id = @media AND name = 'PrimaryMedia' AND TYPE_NAME(system_type_id) = 'bit'
)
    PRINT 'Media.PrimaryMedia is not bit; nothing to change';
-- Schema changes to replicated tables must be made at the publisher, so those are left to a DBA:
--   ALTER TABLE Media ALTER COLUMN PrimaryMedia smallint NULL;
ELSE IF EXISTS (SELECT 1 FROM sys.tables WHERE object_id = @media AND (is_merge_published = 1 OR is_replicated = 1))
     OR EXISTS (SELECT 1 FROM sys.triggers WHERE parent_id = @media AND name LIKE 'MSmerge[_]%')
     OR EXISTS (SELECT 1 FROM sys.indexes WHERE object_id = @media AND name LIKE 'MSmerge[_]%')
    PRINT 'Media is replicated; skipping PrimaryMedia change. A DBA must make it at the publisher.';
ELSE
    ALTER TABLE Media ALTER COLUMN PrimaryMedia smallint NULL;
