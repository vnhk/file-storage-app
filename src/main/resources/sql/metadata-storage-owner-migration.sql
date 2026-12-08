-- Run once after Hibernate has created the owner-scoped unique key.
-- Remove the old global path/filename key so different storage roots can
-- contain the same logical path and filename.
ALTER TABLE Metadata DROP INDEX UKeqwwb81kshrl3yfu8paj4dfnx;
