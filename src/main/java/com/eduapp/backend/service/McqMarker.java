package com.eduapp.backend.service;

import com.eduapp.backend.model.Question;
import com.eduapp.backend.model.QuestionOption;
import com.eduapp.backend.model.QuestionType;
import com.eduapp.backend.model.StudentAnswer;

/**
 * Marks multiple-choice answers directly from the answer key, with no AI call. An MCQ has exactly one
 * right answer, so asking a model is slower, costs money and, if the AI is unavailable, leaves a student
 * with no score at all. Marks are written together with a feedback line: that line is also what the
 * AI-marking checkpoint treats as "already marked", so only essay answers are ever sent to the model.
 */
final class McqMarker {

    private McqMarker() {
    }

    /**
     * Marks the answer if its question is an MCQ with a defined correct option.
     *
     * @return true if the answer was marked here (and must not be sent to the AI)
     */
    static boolean markIfObjective(StudentAnswer answer) {
        Question q = answer.getQuestion();
        if (q == null || q.getType() != QuestionType.MCQ || q.getOptions() == null) {
            return false;
        }
        QuestionOption correct = q.getOptions().stream()
                .filter(o -> Boolean.TRUE.equals(o.getIsCorrect())).findFirst().orElse(null);
        if (correct == null) {
            return false; // no answer key: leave it to the AI path rather than guess
        }
        int max = q.getMarks() != null ? q.getMarks() : 0;
        QuestionOption chosen = answer.getSelectedOption();
        if (chosen == null) {
            answer.setMarksAwarded(0);
            answer.setAiFeedback("Not answered. The correct answer was " + label(correct) + ".");
        } else if (Boolean.TRUE.equals(chosen.getIsCorrect())) {
            answer.setMarksAwarded(max);
            answer.setAiFeedback("Correct.");
        } else {
            answer.setMarksAwarded(0);
            answer.setAiFeedback("Incorrect. The correct answer was " + label(correct) + ".");
        }
        return true;
    }

    private static String label(QuestionOption o) {
        String key = o.getKeyLabel();
        String text = o.getText();
        if (key != null && !key.isBlank() && text != null) {
            return key + " (" + text + ")";
        }
        return key != null && !key.isBlank() ? key : String.valueOf(text);
    }
}
