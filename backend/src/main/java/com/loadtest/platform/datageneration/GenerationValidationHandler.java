package com.loadtest.platform.datageneration;

import com.loadtest.platform.common.ApiResponse;
import java.util.regex.Pattern;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Order(0)
@RestControllerAdvice(assignableTypes = {DataGenerationController.class, GenerationLibraryController.class})
public class GenerationValidationHandler {
    private static final Pattern IMPORT_FIELD = Pattern.compile("configs\\[(\\d+)](?:\\.(.*))?");
    private static final Pattern TABLE_FIELD = Pattern.compile("tables\\[(\\d+)](?:\\.(rules|links)\\[(\\d+)])?(?:\\..*)?");

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Void> invalidFormat() {
        return ApiResponse.error("造数配置格式无效，请检查字段类型和数值范围");
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Void> invalidConfiguration(MethodArgumentNotValidException exception) {
        FieldError error = exception.getBindingResult().getFieldError();
        if (error == null || error.getDefaultMessage() == null) {
            return ApiResponse.error("请检查交易造数配置中的必填项");
        }
        String path = error.getField().replaceFirst("^config[.]", "");
        var imported = IMPORT_FIELD.matcher(path);
        String prefix = "";
        if (imported.matches()) {
            prefix = "第 " + (Integer.parseInt(imported.group(1)) + 1) + " 条交易，";
            path = imported.group(2) == null ? "" : imported.group(2);
        }
        var field = TABLE_FIELD.matcher(path);
        if (!field.matches()) {
            return ApiResponse.error(prefix + error.getDefaultMessage());
        }
        String location = prefix + "第 " + (Integer.parseInt(field.group(1)) + 1) + " 张样本表";
        if (field.group(2) != null) {
            String kind = field.group(2).equals("rules") ? "字段规则" : "表关联";
            location += "的第 " + (Integer.parseInt(field.group(3)) + 1) + " 条" + kind;
        }
        return ApiResponse.error(location + "，" + error.getDefaultMessage());
    }
}
