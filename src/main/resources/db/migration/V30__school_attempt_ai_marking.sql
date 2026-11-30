-- AI marking of class-paper (school tier) attempts. MCQ is still marked deterministically at submit;
-- free-text answers are marked asynchronously by the AI. State is tracked per attempt so the
-- teacher/student UIs can show "in progress" / "failed - retry" instead of a silent 0.
ALTER TABLE school_paper_attempts
    ADD COLUMN IF NOT EXISTS ai_marking_status VARCHAR(20),
    ADD COLUMN IF NOT EXISTS ai_marking_error TEXT,
    ADD COLUMN IF NOT EXISTS ai_overall_feedback TEXT;
