package com.loadtest.platform.datageneration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class GenerationConnectionTest {
    @Test
    void rewritesBatchInsertsOnlyForMysqlWriterConnections() throws Exception {
        String url = "jdbc:mysql://localhost:2883/test?characterEncoding=UTF-8";
        var options = DataGenerationService.connectionOptions(url, true);
        var info = DriverManager.getDriver(url).getPropertyInfo(url, options);
        assertThat(Arrays.stream(info).filter(p -> p.name.equals("rewriteBatchedStatements"))
                .map(p -> p.value)).containsExactly("true");
        assertThat(DataGenerationService.connectionOptions(url, false)).isEmpty();
        assertThat(DataGenerationService.connectionOptions("jdbc:oracle:thin:@//localhost:1521/test", true)).isEmpty();
    }

    @Test
    void preservesExplicitDriverOptions() {
        String url = "jdbc:mysql://localhost/test?useSSL=true&rewriteBatchedStatements=false";
        assertThat(DataGenerationService.connectionOptions(url, true)).isEmpty();
        assertThat(DataGenerationService.connectionOptions("jdbc:mysql://localhost/test?rewriteBatchedStatements=true", true)).isEmpty();
    }
}
