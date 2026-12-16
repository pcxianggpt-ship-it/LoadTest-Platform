package com.loadtest.platform.datageneration;

import com.loadtest.platform.cleanup.BusinessDatabase;
import com.loadtest.platform.projectconfig.BusinessDatabaseService;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.function.Consumer;
import java.util.zip.GZIPOutputStream;

final class ParameterDataExporter {
    record Progress(String status, long rows, long files, List<String> columns) {}

    private final Consumer<Progress> update;
    private List<String> columns = List.of();
    private long rows;
    private long files;

    ParameterDataExporter(Consumer<Progress> update) {
        this.update = update;
    }

    void export(BusinessDatabase database, String sql, Path archive) throws SQLException, IOException {
        try (Connection spool = DriverManager.getConnection("jdbc:sqlite:")) {
            try (var statement = spool.createStatement()) {
                statement.execute("PRAGMA temp_store = FILE");
                statement.execute("PRAGMA cache_size = -8192");
                statement.execute("PRAGMA journal_mode = OFF");
                statement.execute("""
                        CREATE TABLE records (userid TEXT, seq INTEGER, line BLOB NOT NULL,
                                              PRIMARY KEY (userid, seq)) WITHOUT ROWID
                        """);
            }
            spool.setAutoCommit(false);
            read(database, sql, spool);
            spool.commit();
            update.accept(new Progress("packing", rows, 0, columns));
            pack(spool, archive);
        }
        update.accept(new Progress("success", rows, files, columns));
    }

    private void read(BusinessDatabase database, String sql, Connection spool) throws SQLException {
        String url = database.getJdbcUrl().toLowerCase(Locale.ROOT);
        Properties options = new Properties();
        if (url.startsWith("jdbc:oceanbase:")) {
            options.setProperty("useCursorFetch", "true");
        }
        try (Connection source = BusinessDatabaseService.open(database, options)) {
            if (url.startsWith("jdbc:sqlite:")) {
                try (var statement = source.createStatement()) {
                    statement.execute("PRAGMA query_only = ON");
                }
            } else {
                source.setReadOnly(true);
            }
            source.setAutoCommit(false);
            try (var statement = source.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                statement.setFetchSize(url.startsWith("jdbc:mysql:") ? Integer.MIN_VALUE : 128);
                try (var result = statement.executeQuery()) {
                    store(result, spool);
                }
            } finally {
                source.rollback();
            }
        }
    }

    private void store(ResultSet result, Connection spool) throws SQLException {
        int key = inspect(result.getMetaData());
        try (var insert = spool.prepareStatement("INSERT INTO records VALUES (?, ?, ?)")) {
            StringBuilder line = new StringBuilder();
            while (result.next()) {
                if (Thread.currentThread().isInterrupted()) throw new SQLException("导出已中止");
                line.setLength(0);
                String userid = null;
                for (int i = 1; i <= columns.size(); i++) {
                    if (i > 1) line.append(',');
                    String value = result.getString(i);
                    if (i == key) userid = value;
                    if (value != null) appendField(line, value);
                }
                if (userid == null || userid.isBlank()) {
                    throw new IllegalArgumentException("查询结果第 " + (rows + 1) + " 行的 userid 为空，请先过滤或补全");
                }
                insert.setString(1, userid);
                insert.setLong(2, ++rows);
                insert.setBytes(3, line.append('\n').toString().getBytes(StandardCharsets.UTF_8));
                insert.executeUpdate();
                if (rows % 5000 == 0) {
                    update.accept(new Progress("reading", rows, 0, columns));
                }
            }
        }
        if (rows == 0) throw new IllegalArgumentException("没有查到数据，请检查查询条件");
    }

    private int inspect(ResultSetMetaData metadata) throws SQLException {
        int key = 0;
        List<String> names = new ArrayList<>();
        for (int i = 1; i <= metadata.getColumnCount(); i++) {
            String name = metadata.getColumnLabel(i);
            names.add(name);
            if ("userid".equalsIgnoreCase(name)) {
                if (key != 0) throw new IllegalArgumentException("返回了多个 userid 列，请用别名区分");
                key = i;
            }
            switch (metadata.getColumnType(i)) {
                case Types.BLOB, Types.CLOB, Types.NCLOB, Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY ->
                        throw new IllegalArgumentException("请先在 SQL 中把大对象或二进制列 " + name + " 转为短文本");
                default -> {}
            }
        }
        if (key == 0) throw new IllegalArgumentException("查询结果必须包含 userid 列，可使用 AS userid 指定别名");
        columns = List.copyOf(names);
        return key;
    }

    private static void appendField(StringBuilder line, String value) {
        if (value.indexOf(',') >= 0 || value.indexOf('"') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            line.append('"').append(value.replace("\"", "\"\"")).append('"');
        } else {
            line.append(value);
        }
    }

    private void pack(Connection spool, Path archive) throws SQLException, IOException {
        try (var sizes = spool.createStatement();
             var lines = spool.createStatement();
             var groups = sizes.executeQuery("SELECT count(*), sum(length(line)) FROM records GROUP BY userid ORDER BY userid");
             var data = lines.executeQuery("SELECT line FROM records ORDER BY userid, seq");
             var output = new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(archive), 65536))) {
            byte[] padding = new byte[1024];
            while (groups.next()) {
                long count = groups.getLong(1);
                long size = groups.getLong(2);
                writeTarHeader(output, ++files + ".txt", size);
                for (long i = 0; i < count; i++) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("导出已中止");
                    if (!data.next()) throw new IOException("参数化数据不完整");
                    output.write(data.getBytes(1));
                }
                output.write(padding, 0, (int) ((512 - size % 512) % 512));
                if (files % 100 == 0) {
                    update.accept(new Progress("packing", rows, files, columns));
                }
            }
            output.write(padding);
        }
    }

    private static void writeTarHeader(OutputStream output, String name, long size) throws IOException {
        byte[] header = new byte[512];
        ByteBuffer bytes = ByteBuffer.wrap(header);
        bytes.put(name.getBytes(StandardCharsets.US_ASCII));
        putOctal(header, 100, 7, 0644);
        putOctal(header, 108, 7, 0);
        putOctal(header, 116, 7, 0);
        if (size < (1L << 33)) {
            putOctal(header, 124, 11, size);
        } else {
            header[124] = (byte) 0x80;
            bytes.putLong(128, size);
        }
        putOctal(header, 136, 11, System.currentTimeMillis() / 1000);
        Arrays.fill(header, 148, 156, (byte) ' ');
        header[156] = '0';
        bytes.position(257).put("ustar".getBytes(StandardCharsets.US_ASCII));
        bytes.position(263).put((byte) '0').put((byte) '0');
        int checksum = 0;
        for (byte value : header) checksum += value & 0xff;
        putOctal(header, 148, 6, checksum);
        header[154] = 0;
        output.write(header);
    }

    private static void putOctal(byte[] header, int offset, int width, long value) {
        for (int i = offset + width - 1; i >= offset; i--) {
            header[i] = (byte) ('0' + (value & 7));
            value >>>= 3;
        }
    }
}
