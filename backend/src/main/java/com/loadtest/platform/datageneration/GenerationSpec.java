package com.loadtest.platform.datageneration;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.List;

public record GenerationSpec(
        @NotBlank(message = "请填写交易名称") @Size(max = 120, message = "交易名称最多 120 个字符") String name,
        @Size(max = 120, message = "交易编码最多 120 个字符") String transactionCode,
        @NotNull(message = "请选择业务数据源") @Positive(message = "请选择业务数据源") Long databaseId,
        @Positive(message = "生成主表记录数必须大于 0") Long count,
        @Min(value = 1, message = "每批主表记录数应为 1 至 10000")
        @Max(value = 10000, message = "每批主表记录数应为 1 至 10000") int batchSize,
        @NotEmpty(message = "请至少填写一张样本表") @Size(max = 30, message = "最多配置 30 张样本表")
        List<@NotNull(message = "请填写样本表") @Valid Table> tables,
        List<@NotNull(message = "请填写共享字段") @Valid SharedField> sharedFields
) {
    public record Table(
            @NotBlank(message = "请填写目标表名") String name,
            @NotBlank(message = "请填写取样条件") @Size(max = 20000, message = "取样条件 最多 20000 个字符") String query,
            @Positive(message = "主表生成数量必须大于 0") Long count,
            List<@NotNull(message = "请填写字段规则") @Valid Rule> rules,
            List<@NotNull(message = "请填写表关联") @Valid Link> links,
            @Positive(message = "请选择有效的数据源") Long databaseId
    ) {
        public Table(String name, String query, Long count, List<Rule> rules, List<Link> links) {
            this(name, query, count, rules, links, null);
        }
    }

    @JsonIgnoreProperties({"sourceTable", "sourceColumn"})
    public record SharedField(
            @NotNull(message = "请配置共享字段规则") @Valid Rule rule
    ) {}

    public record Rule(
            @NotBlank(message = "请填写字段名") String column,
            @NotNull(message = "请选择取值方式")
            @Pattern(regexp = "sequence|enum|default", message = "请选择取值方式") String kind,
            String prefix,
            @JsonAlias("padding") @Min(value = 1, message = "数字位数应为 1 至 1000")
            @Max(value = 1000, message = "数字位数应为 1 至 1000") Integer digits,
            List<String> values,
            List<@NotBlank(message = "请填写字段名") String> additionalColumns,
            boolean primaryKey
    ) {
        public Rule(String column, String kind, String prefix, Integer digits, List<String> values) {
            this(column, kind, prefix, digits, values, null, false);
        }

        List<String> columns() {
            if (additionalColumns == null || additionalColumns.isEmpty()) {
                return List.of(column);
            }
            var names = new ArrayList<String>();
            names.add(column);
            names.addAll(additionalColumns);
            return names;
        }

        @JsonIgnore
        @AssertTrue(message = "请填写递增编号的前缀")
        public boolean isPrefixPresent() {
            return !"sequence".equals(kind) || prefix != null && !prefix.isBlank();
        }

        @JsonIgnore
        @AssertTrue(message = "请填写递增编号的数字位数")
        public boolean isDigitsPresent() {
            return !"sequence".equals(kind) || digits != null;
        }

        @JsonIgnore
        @AssertTrue(message = "请填写至少一个枚举值")
        public boolean isValuesPresent() {
            return !"enum".equals(kind) || values != null && !values.isEmpty()
                    && values.stream().allMatch(value -> value != null && !value.isBlank());
        }
    }

    public record Link(
            @NotBlank(message = "请填写当前表字段") String column,
            @NotBlank(message = "请选择父表") String parentTable,
            @NotBlank(message = "请填写父表字段") String parentColumn,
            @Positive(message = "请选择有效的父表数据源") Long parentDatabaseId
    ) {
        public Link(String column, String parentTable, String parentColumn) {
            this(column, parentTable, parentColumn, null);
        }
    }
}
