package com.loadtest.platform.projectconfig;

import com.loadtest.platform.cleanup.BusinessDatabaseRequest;
import com.loadtest.platform.cleanup.BusinessDatabaseResponse;
import com.loadtest.platform.common.ApiResponse;
import jakarta.validation.Valid;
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
@RequestMapping("/api/projects/{projectId}")
@RequiredArgsConstructor
public class ProjectConfigController {

    private final ProjectConfigService projectConfigService;
    private final BusinessDatabaseService businessDatabases;

    @PostMapping("/business-databases")
    public ApiResponse<BusinessDatabaseResponse> createBusinessDatabase(
            @PathVariable Long projectId,
            @Valid @RequestBody BusinessDatabaseRequest request
    ) {
        return ApiResponse.ok(businessDatabases.createBusinessDatabase(projectId, request));
    }

    @GetMapping("/business-databases")
    public ApiResponse<List<BusinessDatabaseResponse>> listBusinessDatabases(@PathVariable Long projectId) {
        return ApiResponse.ok(businessDatabases.listBusinessDatabases(projectId));
    }

    @PostMapping("/business-databases/{databaseId}/test")
    public ApiResponse<ProjectConnectionTester.Result> testBusinessDatabase(@PathVariable Long projectId, @PathVariable Long databaseId) {
        return ApiResponse.ok(businessDatabases.test(projectId, databaseId));
    }

    @PutMapping("/business-databases/{databaseId}")
    public ApiResponse<BusinessDatabaseResponse> updateBusinessDatabase(
            @PathVariable Long projectId,
            @PathVariable Long databaseId,
            @Valid @RequestBody BusinessDatabaseRequest request
    ) {
        return ApiResponse.ok(businessDatabases.updateBusinessDatabase(projectId, databaseId, request));
    }

    @DeleteMapping("/business-databases/{databaseId}")
    public ApiResponse<Void> deleteBusinessDatabase(@PathVariable Long projectId, @PathVariable Long databaseId) {
        businessDatabases.deleteBusinessDatabase(projectId, databaseId);
        return ApiResponse.ok(null);
    }

    @PutMapping("/jmeter-server")
    public ApiResponse<JMeterServerResponse> upsertJMeterServer(
            @PathVariable Long projectId,
            @Valid @RequestBody JMeterServerRequest request
    ) {
        return ApiResponse.ok(projectConfigService.upsertJMeterServer(projectId, request));
    }

    @GetMapping("/jmeter-server")
    public ApiResponse<JMeterServerResponse> getJMeterServer(@PathVariable Long projectId) {
        return ApiResponse.ok(projectConfigService.getJMeterServer(projectId));
    }

    @PostMapping("/jmeter-server/test")
    public ApiResponse<ProjectConnectionTester.Result> testJMeterServer(
            @PathVariable Long projectId,
            @RequestBody JMeterServerRequest request
    ) {
        return ApiResponse.ok(projectConfigService.testJMeterServer(projectId, request));
    }

    @GetMapping("/jmx-files")
    public ApiResponse<List<String>> listJmxFiles(@PathVariable Long projectId) {
        return ApiResponse.ok(projectConfigService.listJmxFiles(projectId));
    }

    @PutMapping("/datasources/{datasourceType}")
    public ApiResponse<DatasourceResponse> upsertDatasource(
            @PathVariable Long projectId,
            @PathVariable String datasourceType,
            @Valid @RequestBody DatasourceRequest request
    ) {
        return ApiResponse.ok(projectConfigService.upsertDatasource(projectId, datasourceType, request));
    }

    @PostMapping("/datasources/{datasourceType}/test")
    public ApiResponse<ProjectConnectionTester.Result> testDatasource(
            @PathVariable Long projectId,
            @PathVariable String datasourceType,
            @RequestBody DatasourceRequest request
    ) {
        return ApiResponse.ok(projectConfigService.testDatasource(projectId, datasourceType, request));
    }

    @GetMapping("/datasources")
    public ApiResponse<List<DatasourceResponse>> listDatasources(@PathVariable Long projectId) {
        return ApiResponse.ok(projectConfigService.listDatasources(projectId));
    }
}
