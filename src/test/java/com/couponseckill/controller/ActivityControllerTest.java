package com.couponseckill.controller;

import com.couponseckill.common.AdminToken;
import com.couponseckill.common.ApiExceptionHandler;
import com.couponseckill.dto.CreateActivityRequest;
import com.couponseckill.service.ActivityService;
import com.couponseckill.vo.ActivityView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class ActivityControllerTest {

    private static final String CREATE_ACTIVITY = "/api/activities";
    private static final String START = "2099-01-01T09:00:00Z";
    private static final String END = "2099-01-01T10:00:00Z";
    private static final String REQUEST = """
            {
              "name": " 周末优惠券 ",
              "totalStock": 37,
              "startTime": "%s",
              "endTime": "%s"
            }
            """.formatted(START, END);

    @Mock
    private ActivityService activityService;
    private MockMvc mvc;

    @BeforeEach
    void createMockMvc() {
        mvc = MockMvcBuilders.standaloneSetup(new ActivityController(activityService, new AdminToken("test-admin")))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void returns201AndActivityWhenRequestIsValid() throws Exception {
        when(activityService.create(new CreateActivityRequest("周末优惠券", 37, START, END)))
                .thenReturn(new ActivityView("42", "周末优惠券", 37,
                        Instant.parse(START), Instant.parse(END), "NOT_STARTED", true));

        mvc.perform(post(CREATE_ACTIVITY).header("X-Admin-Token", "test-admin")
                        .contentType(MediaType.APPLICATION_JSON).content(REQUEST))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.activityId").isString())
                .andExpect(jsonPath("$.data.activityId").value("42"))
                .andExpect(jsonPath("$.data.totalStock").value(37))
                .andExpect(jsonPath("$.data.status").value("NOT_STARTED"))
                .andExpect(jsonPath("$.data.ready").value(true));
    }

    @Test
    void listsActivitiesWithoutAdminTokenUsingTheDefaultLimit() throws Exception {
        when(activityService.list(50)).thenReturn(List.of(new ActivityView("9223372036854775807",
                "周末优惠券", 37, Instant.parse(START), Instant.parse(END), "NOT_STARTED", false)));

        mvc.perform(get(CREATE_ACTIVITY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].activityId").value("9223372036854775807"))
                .andExpect(jsonPath("$.data[0].ready").value(false));
    }

    @Test
    void acceptsTheMaximumListLimit() throws Exception {
        when(activityService.list(100)).thenReturn(List.of());

        mvc.perform(get(CREATE_ACTIVITY).param("limit", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0", "101", "1.5", "invalid"})
    void rejectsInvalidListLimits(String limit) throws Exception {
        mvc.perform(get(CREATE_ACTIVITY).param("limit", limit))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        verifyNoInteractions(activityService);
    }

    @Test
    void returns400ForNonPositiveStock() throws Exception {
        mvc.perform(post(CREATE_ACTIVITY).header("X-Admin-Token", "test-admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REQUEST.replace("\"totalStock\": 37", "\"totalStock\": 0")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));

        verifyNoInteractions(activityService);
    }

    @Test
    void returns400ForAMalformedJsonBody() throws Exception {
        mvc.perform(post(CREATE_ACTIVITY).header("X-Admin-Token", "test-admin")
                        .contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));

        verifyNoInteractions(activityService);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "wrong-token")
    void returns403WhenAdminTokenIsMissingOrWrong(String token) throws Exception {
        MockHttpServletRequestBuilder request = post(CREATE_ACTIVITY)
                .contentType(MediaType.APPLICATION_JSON).content(REQUEST);
        if (token != null) {
            request.header("X-Admin-Token", token);
        }

        mvc.perform(request)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ADMIN_FORBIDDEN"));

        verifyNoInteractions(activityService);
    }
}
