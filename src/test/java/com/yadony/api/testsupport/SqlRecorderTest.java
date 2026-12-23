package com.yadony.api.testsupport;

import com.yadony.api.auth.UserRepository;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@ActiveProfiles("test")
@DisplayName("SqlRecorder : requêtes du fil du test seulement")
class SqlRecorderTest {

    @Autowired UserRepository userRepository;
    @Autowired EntityManagerFactory entityManagerFactory;

    @Test
    @DisplayName("une requête d'un autre fil (tâche planifiée) pendant la mesure n'est pas comptée")
    void ignoresStatementsFromOtherThreads() throws Exception {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();

        List<String> statements = SqlRecorder.record(() -> {
            userRepository.count();
            Thread scheduled = new Thread(userRepository::count, "scheduling-test");
            scheduled.start();
            scheduled.join();
            userRepository.count();
        });

        assertThat(statements).hasSize(2).allMatch(sql -> sql.contains("users"));
        assertThat(statistics.getPrepareStatementCount())
                .as("le compteur global, lui, voit aussi la requête de l'autre fil").isEqualTo(3);
    }

    @Test
    @DisplayName("rien n'est gardé hors de la mesure, même après une erreur")
    void stopsRecordingAfterTheCall() throws Exception {
        assertThatThrownBy(() -> SqlRecorder.record(() -> {
            throw new IllegalStateException("échec de l'appel");
        })).hasMessage("échec de l'appel");

        userRepository.count();

        assertThat(SqlRecorder.record(() -> { })).isEmpty();
    }

    @Test
    @DisplayName("deux enregistrements imbriqués sont refusés : le premier perdrait ses requêtes")
    void refusesNestedRecording() {
        assertThatThrownBy(() -> SqlRecorder.record(() -> SqlRecorder.record(() -> { })))
                .isInstanceOf(IllegalStateException.class);
    }
}
