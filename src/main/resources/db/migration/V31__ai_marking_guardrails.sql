-- Guardrails + resumable marking for class-paper AI marking.
--  * per-answer checkpoint (ai_marked_at): a failed run resumes with only the unmarked questions
--  * per-attempt try counter / last-run time: bounded retries, back-off, stuck-run detection, daily budget
--  * ai_flagged: the answer text looked like an attempt to instruct the marker (for teacher review)
ALTER TABLE school_student_answers ADD COLUMN IF NOT EXISTS ai_marked_at TIMESTAMP;
ALTER TABLE school_paper_attempts
    ADD COLUMN IF NOT EXISTS ai_marking_tries INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS ai_marking_last_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS ai_flagged BOOLEAN NOT NULL DEFAULT FALSE;
-- answers already marked before this migration count as checkpointed
UPDATE school_student_answers SET ai_marked_at = submitted_at WHERE ai_feedback IS NOT NULL AND ai_marked_at IS NULL;
CREATE INDEX IF NOT EXISTS idx_school_attempts_ai_status ON school_paper_attempts (ai_marking_status, ai_marking_last_at);
