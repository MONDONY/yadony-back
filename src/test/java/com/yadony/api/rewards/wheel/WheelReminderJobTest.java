package com.yadony.api.rewards.wheel;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("WheelReminderJob")
class WheelReminderJobTest {

    @Test
    @DisplayName("un passage en échec est journalisé, le suivant tourne normalement")
    void failureDoesNotEscape() {
        WheelReminderService reminders = mock(WheelReminderService.class);
        when(reminders.remindDue()).thenThrow(new IllegalStateException("base indisponible")).thenReturn(2);
        WheelReminderJob job = new WheelReminderJob(reminders);

        assertThatCode(job::run).doesNotThrowAnyException();
        assertThatCode(job::run).doesNotThrowAnyException();
        verify(reminders, times(2)).remindDue();
    }
}
