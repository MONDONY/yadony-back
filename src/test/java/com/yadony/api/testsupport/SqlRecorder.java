package com.yadony.api.testsupport;

import org.hibernate.resource.jdbc.spi.StatementInspector;

import java.util.ArrayList;
import java.util.List;

/**
 * Requêtes SQL préparées par Hibernate sur le fil du test, et sur lui seul.
 *
 * <p>{@code Statistics#getPrepareStatementCount()} compte pour toute la SessionFactory : une tâche
 * planifiée du contexte ({@code @EnableScheduling}) qui passe pendant la mesure y ajoute ses
 * requêtes, et un test « même nombre de requêtes pour 2 ou 6 éléments » échoue de temps en temps.
 * MockMvc traite la requête HTTP sur le fil appelant : l'enregistrement par fil la voit en entier.
 *
 * <p>Branché pour tout le profil {@code test} par {@code hibernate.session_factory.statement_inspector}
 * ({@code application-test.yml}). Sans effet hors de {@link #record}.
 */
public final class SqlRecorder implements StatementInspector {

    private static final ThreadLocal<List<String>> RECORDING = new ThreadLocal<>();

    @FunctionalInterface
    public interface Call {
        void run() throws Exception;
    }

    /** SQL préparé par {@code call} sur le fil courant, dans l'ordre. */
    public static List<String> record(Call call) throws Exception {
        if (RECORDING.get() != null) {
            throw new IllegalStateException("Enregistrement SQL déjà en cours sur ce fil");
        }
        List<String> statements = new ArrayList<>();
        RECORDING.set(statements);
        try {
            call.run();
        } finally {
            RECORDING.remove();
        }
        return List.copyOf(statements);
    }

    @Override
    public String inspect(String sql) {
        List<String> statements = RECORDING.get();
        if (statements != null) {
            statements.add(sql);
        }
        return sql;
    }
}
