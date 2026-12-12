package com.eduapp.backend.service;

import com.eduapp.backend.model.Question;
import com.eduapp.backend.model.QuestionOption;
import com.eduapp.backend.model.QuestionType;
import com.eduapp.backend.model.StudentAnswer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** MCQs are marked from the answer key, so a student still gets a score when the AI is unavailable. */
class McqMarkerTest {

    private static QuestionOption option(String key, String text, boolean correct) {
        QuestionOption o = new QuestionOption();
        o.setKeyLabel(key);
        o.setText(text);
        o.setIsCorrect(correct);
        return o;
    }

    private static Question mcq(int marks, QuestionOption... options) {
        Question q = new Question();
        q.setType(QuestionType.MCQ);
        q.setMarks(marks);
        q.setOptions(List.of(options));
        return q;
    }

    private static StudentAnswer answer(Question q, QuestionOption chosen) {
        StudentAnswer a = new StudentAnswer();
        a.setQuestion(q);
        a.setSelectedOption(chosen);
        return a;
    }

    @Test
    void correctOptionGetsFullMarksAndCountsAsMarked() {
        QuestionOption right = option("B", "4", true);
        Question q = mcq(2, option("A", "3", false), right);
        StudentAnswer a = answer(q, right);

        assertThat(McqMarker.markIfObjective(a)).isTrue();
        assertThat(a.getMarksAwarded()).isEqualTo(2);
        assertThat(a.getAiFeedback()).isEqualTo("Correct.");
    }

    @Test
    void wrongOptionGetsZeroAndNamesTheRightAnswer() {
        QuestionOption wrong = option("A", "3", false);
        Question q = mcq(2, wrong, option("B", "4", true));
        StudentAnswer a = answer(q, wrong);

        assertThat(McqMarker.markIfObjective(a)).isTrue();
        assertThat(a.getMarksAwarded()).isZero();
        assertThat(a.getAiFeedback()).contains("Incorrect").contains("B (4)");
    }

    @Test
    void unansweredGetsZero() {
        Question q = mcq(1, option("A", "3", false), option("B", "4", true));
        StudentAnswer a = answer(q, null);

        assertThat(McqMarker.markIfObjective(a)).isTrue();
        assertThat(a.getMarksAwarded()).isZero();
        assertThat(a.getAiFeedback()).startsWith("Not answered");
    }

    @Test
    void mcqWithoutAnAnswerKeyIsLeftForTheAi() {
        Question q = mcq(1, option("A", "3", false), option("B", "4", false));
        StudentAnswer a = answer(q, null);

        assertThat(McqMarker.markIfObjective(a)).isFalse();
        assertThat(a.getAiFeedback()).isNull();
    }

    @Test
    void essaysAreLeftForTheAi() {
        Question q = new Question();
        q.setType(QuestionType.ESSAY);
        q.setMarks(10);
        StudentAnswer a = answer(q, null);
        a.setAnswerText("some essay");

        assertThat(McqMarker.markIfObjective(a)).isFalse();
        assertThat(a.getAiFeedback()).isNull();
        assertThat(a.getMarksAwarded()).isNull();
    }
}
