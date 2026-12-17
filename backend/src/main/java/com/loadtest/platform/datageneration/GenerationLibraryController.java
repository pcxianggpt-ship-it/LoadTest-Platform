package com.loadtest.platform.datageneration;

import com.loadtest.platform.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/data-generation")
public class GenerationLibraryController {
    private final DataGenerationService generation;

    public record FolderRequest(Long parentId, String name) {}

    public record CaseRequest(Long folderId,
                              @NotBlank(message = "请填写案例名称") @Size(max = 120, message = "案例名称最多 120 个字符") String name,
                              @Size(max = 1000, message = "案例说明最多 1000 个字符") String description,
                              @NotNull(message = "请填写案例配置") @Valid GenerationSpec config) {}

    @GetMapping("/scenes")
    public ApiResponse<List<DataGenerationService.Scene>> scenes() {
        return ApiResponse.ok(generation.scenes());
    }

    @GetMapping("/scenes/{id}")
    public ApiResponse<DataGenerationService.Scene> scene(@PathVariable long id) {
        return ApiResponse.ok(generation.scene(id));
    }

    @PostMapping("/scenes")
    public ApiResponse<DataGenerationService.Scene> createScene(@Valid @RequestBody CaseRequest request) {
        return ApiResponse.ok(generation.saveScene(null, request.folderId(), request.name(), request.description(), request.config()));
    }

    @PutMapping("/scenes/{id}")
    public ApiResponse<DataGenerationService.Scene> updateScene(@PathVariable long id, @Valid @RequestBody CaseRequest request) {
        return ApiResponse.ok(generation.saveScene(id, request.folderId(), request.name(), request.description(), request.config()));
    }

    @DeleteMapping("/scenes/{id}")
    public ApiResponse<Void> deleteScene(@PathVariable long id) {
        generation.deleteScene(id);
        return ApiResponse.ok(null);
    }

    @GetMapping("/folders")
    public ApiResponse<List<DataGenerationService.Folder>> folders() {
        return ApiResponse.ok(generation.folders());
    }

    @PostMapping("/folders")
    public ApiResponse<DataGenerationService.Folder> create(@RequestBody FolderRequest request) {
        return ApiResponse.ok(generation.saveFolder(null, request.parentId(), request.name()));
    }

    @PutMapping("/folders/{id}")
    public ApiResponse<DataGenerationService.Folder> update(@PathVariable long id, @RequestBody FolderRequest request) {
        return ApiResponse.ok(generation.saveFolder(id, request.parentId(), request.name()));
    }

    @DeleteMapping("/folders/{id}")
    public ApiResponse<Void> delete(@PathVariable long id) {
        generation.deleteFolder(id);
        return ApiResponse.ok(null);
    }
}
