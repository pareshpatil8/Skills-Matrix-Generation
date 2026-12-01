-- R5-fix (PR-F041): an approval names its sampled-validation evidence; a taxonomy draft records who created it
-- (import or clone), so that user cannot activate it (four-eyes, as for methodologies).
ALTER TABLE method_approval ADD sample_review_ref VARCHAR2(500 CHAR);
ALTER TABLE method_approval ADD CONSTRAINT ck_approval_sample CHECK (decision <> 'APPROVED' OR sample_review_ref IS NOT NULL);
ALTER TABLE taxonomy_version ADD created_by VARCHAR2(100 CHAR);
