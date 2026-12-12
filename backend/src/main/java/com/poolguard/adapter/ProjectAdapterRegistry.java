package com.poolguard.adapter;

import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class ProjectAdapterRegistry {
    private final List<ProjectAdapter> adapters;
    @org.springframework.beans.factory.annotation.Autowired
    private com.poolguard.service.ProjectConnectionService connections;

    public ProjectAdapterRegistry(List<ProjectAdapter> adapters) {
        this.adapters = adapters;
    }

    public ProjectAdapter forProject(String projectCode) {
        return all().stream()
            .filter(adapter -> adapter.projectCode().equalsIgnoreCase(projectCode))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("未配置项目适配器: " + projectCode));
    }

    public List<ProjectAdapter> all() {
        return adapters.stream().map(a -> a instanceof NewApiAdapter && connections != null && connections.hasSavedConfiguration()
            ? (ProjectAdapter)connections.adapter() : a).toList();
    }

    public List<ProjectAdapter> enabledAdapters() {
        return all().stream().filter(ProjectAdapter::enabled).toList();
    }
}
