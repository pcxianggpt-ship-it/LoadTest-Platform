package com.loadtest.platform.datageneration;

import com.loadtest.platform.common.ApiResponse;
import com.loadtest.platform.datageneration.GenerationEngine.Deletion;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/data-generation")
public class DataGenerationController {
    private final DataGenerationService generation;
    private final ParameterExportService parameters;

    public record ParameterRequest(@NotNull(message = "请选择业务数据源") Long databaseId,
                                   @NotBlank(message = "请填写查询 SQL") @Size(max = 65536, message = "SQL 过长") String sql) {}

    @PostMapping("/parameters")
    public ApiResponse<ParameterExportService.Status> startParameters(@PathVariable long projectId,
                                                                      @Valid @RequestBody ParameterRequest request) {
        return ApiResponse.ok(parameters.start(projectId, request.databaseId(), request.sql()));
    }

    @GetMapping("/parameters/{id}")
    public ApiResponse<ParameterExportService.Status> parameters(@PathVariable long projectId, @PathVariable UUID id) {
        return ApiResponse.ok(parameters.status(projectId, id));
    }

    @GetMapping("/parameters/{id}/download")
    public ResponseEntity<FileSystemResource> downloadParameters(@PathVariable long projectId, @PathVariable UUID id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType("application/gzip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"jmeter-parameters-" + id + ".tar.gz\"")
                .body(parameters.download(projectId, id));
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

    public record ExportRequest(@NotEmpty(message = "请选择要导出的交易") List<@NotNull Long> ids) {}
    public record ImportRequest(int version,
                                @NotEmpty(message = "配置文件中没有交易") List<@NotNull(message = "请填写交易配置") @Valid GenerationSpec> configs,
                                @NotEmpty(message = "请选择目标数据源") Map<Long, Long> bindings) {}
    public record SceneRequest(Long templateId, Long folderId,
                               @NotBlank(message = "请填写案例名称") @Size(max = 120, message = "案例名称最多 120 个字符") String name,
                               @Size(max = 1000, message = "案例说明最多 1000 个字符") String description) {}

    @PostMapping("/templates/export")
    public ApiResponse<DataGenerationService.Archive> exportTemplates(@PathVariable long projectId,
                                                                      @Valid @RequestBody ExportRequest request) {
        return ApiResponse.ok(generation.exportTemplates(projectId, request.ids()));
    }

    @PostMapping("/templates/import")
    public ApiResponse<List<DataGenerationService.Template>> importTemplates(@PathVariable long projectId,
                                                                             @Valid @RequestBody ImportRequest request) {
        return ApiResponse.ok(generation.importTemplates(projectId, request.version(), request.configs(), request.bindings()));
    }

    @GetMapping("/scenes")
    public ApiResponse<List<DataGenerationService.Scene>> scenes() {
        return ApiResponse.ok(generation.scenes());
    }

    @PostMapping("/scenes")
    public ApiResponse<DataGenerationService.Scene> createScene(@PathVariable long projectId,
                                                                @Valid @RequestBody SceneRequest request) {
        return ApiResponse.ok(generation.saveFromTemplate(projectId, null, request.templateId(),
                request.folderId(), request.name(), request.description()));
    }

    @PutMapping("/scenes/{id}")
    public ApiResponse<DataGenerationService.Scene> updateScene(@PathVariable long projectId, @PathVariable long id,
                                                                @Valid @RequestBody SceneRequest request) {
        return ApiResponse.ok(generation.saveFromTemplate(projectId, id, request.templateId(),
                request.folderId(), request.name(), request.description()));
    }

    @DeleteMapping("/scenes/{id}")
    public ApiResponse<Void> deleteScene(@PathVariable long id) {
        generation.deleteScene(id);
        return ApiResponse.ok(null);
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
