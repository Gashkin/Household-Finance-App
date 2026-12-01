package com.householdfinance.payroll;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest(properties = {"workspace.password=synthetic-pension-workspace-password",
    "spring.datasource.url=jdbc:h2:mem:pension-plan-journey;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class PensionPlanJourneyTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate db;
  Cookie cookie;

  private ResultActions postBody(String path, Object body) throws Exception {
    return mvc.perform(post(path).cookie(cookie).header("X-Workspace-Request","1")
        .contentType("application/json").content(json.writeValueAsBytes(body)));
  }

  private String getBody(String path) throws Exception {
    return mvc.perform(get(path).cookie(cookie)).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
  }

  @Test void previewAndFrozenPlanStaySeparateFromTheLedgerAndSubsequentPayCorrections() throws Exception {
    var unlocked = mvc.perform(post("/api/workspace/unlock").header("X-Workspace-Request","1")
        .contentType("application/json").content("{\"password\":\"synthetic-pension-workspace-password\"}"))
        .andExpect(status().isNoContent()).andReturn().getResponse();
    cookie = new Cookie("workspace_session",unlocked.getHeader("Set-Cookie").split(";",2)[0].split("=",2)[1]);
    ObjectNode slip = json.valueToTree(Map.of("job","Synthetic employer","frequency","MONTHLY",
        "reference","synthetic-jan","date","2026-01-01","regularRun",true,"layout","Synthetic format",
        "amounts",Map.of("regularMinor",400000,"bonusMinor",0,"reimbursementMinor",0,"deductionsMinor",85000,
            "employeeMinor",15000,"employerMinor",30000,"netMinor",300000,"bikMinor",0)));
    postBody("/api/payroll/slips",slip).andExpect(status().isNoContent());
    var saved = json.readTree(getBody("/api/payroll")).get("slips").get(0);
    ObjectNode inputs = json.valueToTree(Map.of("slipId",saved.get("id").asText(),
        "revision",saved.get("revision").asLong(),"asOf","2026-01-02","certainty","ESTIMATED","age",42,
        "earningsMinor",4_000_000,"priorMinor",995_000,"extraMinor",20_000,"rate",40,"source","Synthetic estimate"));
    postBody("/api/payroll/compare",inputs).andExpect(status().isOk())
        .andExpect(jsonPath("$.reliefMinor").value(2000)).andExpect(jsonPath("$.immediateCostMinor").value(20000));
    assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM DECISION_PLANS",Integer.class));
    var plan = postBody("/api/payroll/plan",inputs).andExpect(status().isOk()).andReturn().getResponse();
    String planId = json.readTree(plan.getContentAsString()).get("id").asText();
    postBody("/api/payroll/plan",inputs).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(planId));
    var original = json.readTree(getBody("/api/plans/" + planId));
    assertEquals("PROPOSAL",original.get("status").asText());
    var evidence = original.at("/data/content/evidence");
    assertTrue(evidence.toString().contains("€150.00"));
    assertTrue(evidence.toString().contains("ESTIMATED"));
    assertTrue(evidence.toString().contains("revenue.ie"));
    assertEquals("2026-01-02",evidence.get(1).get("observedOn").asText());
    assertEquals("2026-10-15",evidence.get(2).get("observedOn").asText());
    assertTrue(original.at("/data/content/options/1/impact").asText().contains("Cost if realised €180.00"));

    slip.put("id",saved.get("id").asText()).put("revision",saved.get("revision").asLong());
    ((ObjectNode)slip.get("amounts")).put("employeeMinor",14800).put("netMinor",300200);
    postBody("/api/payroll/slips",slip).andExpect(status().isNoContent());
    postBody("/api/payroll/plan",inputs).andExpect(status().is4xxClientError());
    assertEquals(original,json.readTree(getBody("/api/plans/" + planId)));
    assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM LEDGER_ENTRIES",Integer.class));
    assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM FORECAST_PLANS",Integer.class));

    var malformed = inputs.deepCopy().put("extraMinor",4.9);
    postBody("/api/payroll/compare",malformed).andExpect(status().isBadRequest());
  }
}
