package com.yadony.api.common.supervision;

import org.hibernate.resource.jdbc.spi.StatementInspector;

/** Compte les requêtes SQL de l'échange en cours. Ne lit ni ne change la requête. */
public class ExchangeSqlCounter implements StatementInspector {

    @Override
    public String inspect(String sql) {
        ExchangeTrace.countSql();
        ServiceCalls.countSql();
        return sql;
    }
}
