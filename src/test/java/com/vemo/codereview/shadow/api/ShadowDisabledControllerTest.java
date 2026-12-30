package com.vemo.codereview.shadow.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.vemo.codereview.CodeReviewerApplication;
import com.vemo.codereview.auth.service.AuthTokenService;
import com.vemo.codereview.user.entity.UserEntity;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(classes = CodeReviewerApplication.class, properties = {
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.url=jdbc:h2:mem:shadow-disabled;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
    "code-reviewer.shadow.enabled=false",
    "code-reviewer.app.review-worker.enabled=false"
})
@AutoConfigureMockMvc
class ShadowDisabledControllerTest {
    @Autowired private MockMvc mvc;
    @Autowired private AuthTokenService tokens;
    @Autowired private JdbcTemplate db;

    @Test
    void menuProbeWorksWithoutMigrationAndOtherEndpointsAreAbsent() throws Exception {
        UserEntity user = new UserEntity();
        user.setId(1L);
        user.setRole("ADMIN");
        String token = "Bearer " + tokens.createToken(user);
        mvc.perform(get("/api/shadow/access").header("Authorization", token)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.admin").value(false)).andExpect(jsonPath("$.data.visible").value(false))
            .andExpect(jsonPath("$.data.projects").isEmpty());
        mvc.perform(get("/api/shadow/projects").header("Authorization", token)).andExpect(status().isNotFound());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM information_schema.tables"
            + " WHERE table_name IN ('review_shadow_project','review_shadow_task')", Integer.class)).isZero();
    }
}
