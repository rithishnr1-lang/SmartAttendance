package com.smartattendance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SmartAttendanceIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    private String loginAndGetToken(String username, String password) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "usernameOrEmail", username,
                "password", password
        ));
        MvcResult res = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andReturn();
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        return json.get("token").asText();
    }

    @Test
    void roleBasedAccessControlAndInvalidLogin() throws Exception {
        // Invalid password rejected
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "usernameOrEmail", "admin",
                                "password", "WrongPass"
                        ))))
                .andExpect(status().isUnauthorized());

        String studentToken = loginAndGetToken("s_24cse001", "Student@123");
        String teacherToken = loginAndGetToken("t_sharma", "Teacher@123");
        String adminToken = loginAndGetToken("admin", "Admin@123");

        // Unauthenticated blocked
        mockMvc.perform(get("/api/admin/dashboard")).andExpect(status().isUnauthorized());

        // Cross-role blocked
        mockMvc.perform(get("/api/admin/dashboard")
                        .header("Authorization", "Bearer " + studentToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/dashboard")
                        .header("Authorization", "Bearer " + teacherToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/student/dashboard")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isForbidden());

        // Valid role permitted
        mockMvc.perform(get("/api/admin/dashboard")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalDepartments").value(org.hamcrest.Matchers.greaterThanOrEqualTo(3)));

        // Student and Admin are restricted from creating teacher QR sessions (403 Forbidden)
        String createSessionBody = objectMapper.writeValueAsString(Map.of(
                "subjectId", 1,
                "topic", "Unauthorized Attempt",
                "durationMinutes", 10
        ));
        mockMvc.perform(post("/api/teacher/sessions")
                        .header("Authorization", "Bearer " + studentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createSessionBody))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/teacher/sessions")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createSessionBody))
                .andExpect(status().isForbidden());
    }

    @Test
    void endToEndQrSessionDuplicatePreventionAndPercentageCalculation() throws Exception {
        String teacherToken = loginAndGetToken("t_sharma", "Teacher@123");
        String studentToken = loginAndGetToken("s_24cse001", "Student@123");
        String otherClassStudentToken = loginAndGetToken("s_24ece001", "Student@123");

        // Teacher fetches assigned subjects and selects CS501 (CSE-5A)
        MvcResult subjRes = mockMvc.perform(get("/api/teacher/subjects")
                        .header("Authorization", "Bearer " + teacherToken))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode subjects = objectMapper.readTree(subjRes.getResponse().getContentAsString());
        assertThat(subjects.size()).isGreaterThan(0);
        long cs501Id = -1;
        for (JsonNode s : subjects) {
            if ("CS501".equals(s.get("code").asText())) {
                cs501Id = s.get("id").asLong();
                break;
            }
        }
        assertThat(cs501Id).isPositive();

        // Create QR session
        MvcResult sessionRes = mockMvc.perform(post("/api/teacher/sessions")
                        .header("Authorization", "Bearer " + teacherToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "subjectId", cs501Id,
                                "topic", "MVCC Isolation Levels",
                                "durationMinutes", 15
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.qrToken").isNotEmpty())
                .andExpect(jsonPath("$.qrCodeDataUrl").value(org.hamcrest.Matchers.startsWith("data:image/png;base64,")))
                .andReturn();
        JsonNode sessionJson = objectMapper.readTree(sessionRes.getResponse().getContentAsString());
        long sessionId = sessionJson.get("id").asLong();
        String qrToken = sessionJson.get("qrToken").asText();

        // Cross-class student blocked
        mockMvc.perform(post("/api/student/attendance/qr")
                        .header("Authorization", "Bearer " + otherClassStudentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("qrToken", qrToken))))
                .andExpect(status().isBadRequest());

        // Enrolled student checks in via QR
        mockMvc.perform(post("/api/student/attendance/qr")
                        .header("Authorization", "Bearer " + studentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("qrToken", "SMARTATTEND:" + qrToken))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PRESENT"))
                .andExpect(jsonPath("$.markedVia").value("QR_SCAN"));

        // Duplicate QR check-in blocked with 409 Conflict
        mockMvc.perform(post("/api/student/attendance/qr")
                        .header("Authorization", "Bearer " + studentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("qrToken", qrToken))))
                .andExpect(status().isConflict());

        // Student dashboard reflects updated percentage
        mockMvc.perform(get("/api/student/dashboard")
                        .header("Authorization", "Bearer " + studentToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalSessions").value(4))
                .andExpect(jsonPath("$.attendedSessions").value(4))
                .andExpect(jsonPath("$.overallPercentage").value(100.0));

        // Teacher closes session with autoMarkAbsent=true -> remaining 2 CSE-5A students marked ABSENT
        mockMvc.perform(post("/api/teacher/sessions/" + sessionId + "/close?autoMarkAbsent=true")
                        .header("Authorization", "Bearer " + teacherToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.presentCount").value(1))
                .andExpect(jsonPath("$.absentCount").value(2));
    }

    @Test
    void adminCrudAndPdfCsvReports() throws Exception {
        String adminToken = loginAndGetToken("admin", "Admin@123");

        // Create Department
        MvcResult deptRes = mockMvc.perform(post("/api/admin/departments")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "code", "CIVIL",
                                "name", "Civil Engineering",
                                "description", "Structural & Environmental Engineering"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long deptId = objectMapper.readTree(deptRes.getResponse().getContentAsString()).get("id").asLong();

        // Create Class in CIVIL
        mockMvc.perform(post("/api/admin/classes")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "CIV-3A",
                                "semester", 3,
                                "section", "A",
                                "academicYear", "2026-2027",
                                "departmentId", deptId
                        ))))
                .andExpect(status().isCreated());

        // Export CSV Report
        MvcResult csvRes = mockMvc.perform(get("/api/reports/attendance/csv")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andReturn();
        String csvText = csvRes.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(csvText).contains("Roll Number,Student Name,Status");

        // Export PDF Report
        MvcResult pdfRes = mockMvc.perform(get("/api/reports/attendance/pdf")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF))
                .andReturn();
        byte[] pdfBytes = pdfRes.getResponse().getContentAsByteArray();
        assertThat(new String(pdfBytes, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("%PDF");
    }
}
