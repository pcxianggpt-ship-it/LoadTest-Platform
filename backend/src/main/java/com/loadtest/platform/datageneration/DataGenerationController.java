package com.loadtest.platform.datageneration;

import com.loadtest.platform.common.ApiResponse;
import com.loadtest.platform.datageneration.GenerationEngine.Deletion;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/data-generation")
public class DataGenerationController {
    private static final Pattern TABLE_FIELD = Pattern.compile("tables\\[(\\d+)](?:\\.(rules|links)\\[(\\d+)])?(?:\\..*)?");
    private final DataGenerationService generation;

    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Void> invalidConfiguration(MethodArgumentNotValidException exception) {
        FieldError error = exception.getBindingResult().getFieldError();
        if (error == null || error.getDefaultMessage() == null) {
            return ApiResponse.error("请检查交易造数配置中的必填项");
        }
        var field = TABLE_FIELD.matcher(error.getField().replaceFirst("^config[.]", ""));
        if (!field.matches()) {
            return ApiResponse.error(error.getDefaultMessage());
        }
        String location = "第 " + (Integer.parseInt(field.group(1)) + 1) + " 张样本表";
        if (field.group(2) != null) {
            String kind = field.group(2).equals("rules") ? "字段规则" : "表关联";
            location += "的第 " + (Integer.parseInt(field.group(3)) + 1) + " 条" + kind;
        }
        return ApiResponse.error(location + "，" + error.getDefaultMessage());
    }

    public record Selection(@NotNull(message = "请填写造数配置") @Valid GenerationSpec config,
                            @NotEmpty(message = "请至少选择一张要重造的表") List<Integer> tableIndexes,
                            List<@NotNull(message = "请确认重造范围") Deletion> deletions) {}

    @PostMapping("/preview/rebuild")
    public ApiResponse<GenerationEngine.Preview> previewSelected(@PathVariable long projectId,
                                                                @Valid @RequestBody Selection request) {
        return ApiResponse.ok(generation.preview(projectId, request.config(), request.tableIndexes()));
    }

    @PostMapping("/jobs/rebuild")
    public ApiResponse<DataGenerationService.Job> startSelected(@PathVariable long projectId,
                                                                @Valid @RequestBody Selection request) {
        return ApiResponse.ok(generation.start(projectId, request.config(), request.tableIndexes(), request.deletions()));
    }

    @PostMapping("/inspect")
    public ApiResponse<List<GenerationEngine.Inspection>> inspect(@PathVariable long projectId,
                                                                  @Valid @RequestBody GenerationSpec config) {
        return ApiResponse.ok(generation.inspect(projectId, config));
    }

    @PostMapping("/preview")
    public ApiResponse<GenerationEngine.Preview> preview(@PathVariable long projectId,
                                                          @Valid @RequestBody GenerationSpec config) {
        return ApiResponse.ok(generation.preview(projectId, config, null));
    }

    @GetMapping("/templates")
    public ApiResponse<List<DataGenerationService.Template>> templates(@PathVariable long projectId) {
        return ApiResponse.ok(generation.templates(projectId));
    }

    @PostMapping("/templates")
    public ApiResponse<DataGenerationService.Template> createTemplate(@PathVariable long projectId,
                                                                      @Valid @RequestBody GenerationSpec config) {
        return ApiResponse.ok(generation.saveTemplate(projectId, null, config));
    }

    @PutMapping("/templates/{id}")
    public ApiResponse<DataGenerationService.Template> updateTemplate(@PathVariable long projectId, @PathVariable long id,
                                                                      @Valid @RequestBody GenerationSpec config) {
        return ApiResponse.ok(generation.saveTemplate(projectId, id, config));
    }

    @DeleteMapping("/templates/{id}")
    public ApiResponse<Void> deleteTemplate(@PathVariable long projectId, @PathVariable long id) {
        generation.deleteTemplate(projectId, id);
        return ApiResponse.ok(null);
    }

    @GetMapping("/jobs")
    public ApiResponse<List<DataGenerationService.Job>> jobs(@PathVariable long projectId) {
        return ApiResponse.ok(generation.jobs(projectId));
    }

    @PostMapping("/jobs")
    public ApiResponse<DataGenerationService.Job> start(@PathVariable long projectId,
                                                        @Valid @RequestBody GenerationSpec config) {
        return ApiResponse.ok(generation.start(projectId, config, null, null));
    }

    @PostMapping("/jobs/{id}/pause")
    public ApiResponse<DataGenerationService.Job> pause(@PathVariable long projectId, @PathVariable long id) {
        return ApiResponse.ok(generation.pause(projectId, id));
    }

    @PostMapping("/jobs/{id}/resume")
    public ApiResponse<DataGenerationService.Job> resume(@PathVariable long projectId, @PathVariable long id) {
        return ApiResponse.ok(generation.resume(projectId, id));
    }

    @PostMapping("/jobs/{id}/resolve")
    public ApiResponse<DataGenerationService.Job> resolve(@PathVariable long projectId, @PathVariable long id,
                                                          @RequestParam boolean committed) {
        return ApiResponse.ok(generation.resolve(projectId, id, committed));
    }
}
