package com.vemo.codereview.project.service;

import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.dashboard.mapper.ProjectProfileMapper;
import org.springframework.stereotype.Service;

@Service
public class ProjectConfigService {

    private final ProjectProfileMapper projectProfileMapper;

    public ProjectConfigService(ProjectProfileMapper projectProfileMapper) {
        this.projectProfileMapper = projectProfileMapper;
    }

    public ProjectProfileEntity findById(Long id) {
        if (id == null) {
            return null;
        }
        return projectProfileMapper.selectById(id);
    }
}
