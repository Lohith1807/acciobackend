package com.tomato.delivery;

import com.tomato.delivery.config.AppProperties;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

public final class TestFixtures {

    public static final String TEST_JWT_SECRET = "test-secret-at-least-32-bytes-long-for-hs256";
    public static final String TEST_WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    private TestFixtures() {}

    public static AppProperties defaultProperties() {
        return new AppProperties(
                new AppProperties.Jwt(TEST_JWT_SECRET, 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment(TEST_WEBHOOK_SECRET, 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 100, 50, true, 2.5),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(25.0, 300, 15000),
                new AppProperties.RateLimit(false, 100, 200, false)
        );
    }

    public static AppProperties propertiesWithRateLimit(double rps, double burst, boolean trustForwarded) {
        return new AppProperties(
                new AppProperties.Jwt(TEST_JWT_SECRET, 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment(TEST_WEBHOOK_SECRET, 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 100, 50, true, 2.5),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(25.0, 300, 15000),
                new AppProperties.RateLimit(true, rps, burst, trustForwarded)
        );
    }

    public static TransactionTemplate directTxTemplate() {
        return new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                TransactionStatus status = new SimpleTransactionStatus();
                return action.doInTransaction(status);
            }
        };
    }
}
