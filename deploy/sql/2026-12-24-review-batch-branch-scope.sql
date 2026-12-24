-- Manual review may include every remote branch, beyond the configured project scope length.
ALTER TABLE code_review_batch MODIFY COLUMN branch_scope MEDIUMTEXT NULL;
