package com.rpa.financial_intelligence_system.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rpa.financial_intelligence_system.common.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.flowable.bpmn.converter.BpmnXMLConverter;
import org.flowable.bpmn.model.BpmnModel;
import org.flowable.bpmn.model.UserTask;
import org.flowable.engine.HistoryService;
import org.flowable.engine.IdentityService;
import org.flowable.engine.RepositoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.engine.history.HistoricProcessInstance;
import org.flowable.engine.repository.Deployment;
import org.flowable.engine.repository.ProcessDefinition;
import org.flowable.task.api.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.xml.stream.XMLInputFactory;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 工作流控制器：基于 Flowable BPMN 2.0 的流程设计、部署、运行与审批。
 */
@Tag(name = "工作流", description = "基于 Flowable BPMN 2.0 的流程设计、部署、运行与审批")
@RestController
@RequestMapping("/api/workflow")
public class WorkflowController {

    private static final Logger log = LoggerFactory.getLogger(WorkflowController.class);

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final RepositoryService repository;
    private final RuntimeService runtime;
    private final TaskService tasks;
    private final HistoryService history;
    private final IdentityService identity;

    public WorkflowController(JdbcClient jdbc, ObjectMapper mapper, RepositoryService repository,
                              RuntimeService runtime, TaskService tasks, HistoryService history,
                              IdentityService identity) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.repository = repository;
        this.runtime = runtime;
        this.tasks = tasks;
        this.history = history;
        this.identity = identity;
    }

    /**
     * 流程节点定义。
     */
    record NodeReq(@NotBlank String name, String assignee) {
    }

    /**
     * 流程定义新增/修改表单。
     */
    record DefinitionReq(@NotBlank String processKey, @NotBlank String name, String description,
                         @NotEmpty List<NodeReq> nodes, Boolean enabled, String bpmnXml) {
    }

    /**
     * 发起流程请求。
     */
    record StartReq(@NotNull Long definitionId, @NotBlank String businessTitle,
                    Map<String, Object> businessData) {
    }

    /**
     * 审批处理请求。
     */
    record HandleReq(@NotBlank String action, String comment) {
    }

    /**
     * 查询已保存的 BPMN 流程定义。
     */
    @Operation(summary = "查询 BPMN 流程定义")
    @GetMapping("/definitions")
    @PreAuthorize("hasAuthority('workflow:list')")
    ApiResponse<?> definitions() {
        var rows = jdbc.sql("SELECT id,process_key,name,description,nodes::text nodes,enabled,bpmn_xml,"
                        + "deployment_id,process_definition_id,created_at,updated_at FROM wf_definition ORDER BY id DESC")
                .query().listOfRows();
        rows.forEach(r -> {
            r.put("nodes", parse((String) r.get("nodes")));
            r.put("engine", "Flowable BPMN 2.0");
        });
        return ApiResponse.ok(rows);
    }

    /**
     * 创建流程定义并部署到 Flowable 引擎。
     */
    @Operation(summary = "创建并部署 BPMN 流程")
    @PostMapping("/definitions")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    @Transactional
    ApiResponse<?> add(@Valid @RequestBody DefinitionReq q, Authentication a) {
        long id = jdbc.sql("INSERT INTO wf_definition(process_key,name,description,nodes,enabled,created_by) "
                        + "VALUES(:k,:n,:d,cast(:nodes as jsonb),:e,:u) RETURNING id")
                .param("k", q.processKey()).param("n", q.name()).param("d", q.description())
                .param("nodes", json(q.nodes())).param("e", q.enabled() == null || q.enabled())
                .param("u", uid(a)).query(Long.class).single();
        deploy(id, q);
        log.info("创建并部署流程定义完成 id={} processKey={} name={} user={}",
                id, q.processKey(), q.name(), a.getName());
        return ApiResponse.ok(Map.of("id", id));
    }

    /**
     * 修改流程定义并重新部署。
     */
    @Operation(summary = "修改并重新部署 BPMN 流程")
    @PutMapping("/definitions/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    @Transactional
    ApiResponse<?> edit(@PathVariable long id, @Valid @RequestBody DefinitionReq q) {
        jdbc.sql("UPDATE wf_definition SET process_key=:k,name=:n,description=:d,nodes=cast(:nodes as jsonb),"
                        + "enabled=:e,updated_at=now() WHERE id=:id")
                .param("k", q.processKey()).param("n", q.name()).param("d", q.description())
                .param("nodes", json(q.nodes())).param("e", q.enabled() == null || q.enabled())
                .param("id", id).update();
        deploy(id, q);
        log.info("修改并重新部署流程定义完成 id={} processKey={} name={}", id, q.processKey(), q.name());
        return ApiResponse.ok();
    }

    /**
     * 删除流程定义（存在历史运行记录时禁止删除），同时清理引擎部署。
     */
    @Operation(summary = "删除 BPMN 流程定义")
    @DeleteMapping("/definitions/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    @Transactional
    ApiResponse<?> delete(@PathVariable long id) {
        var d = definition(id);
        String pd = (String) d.get("process_definition_id");
        if (pd != null && history.createHistoricProcessInstanceQuery().processDefinitionId(pd).count() > 0) {
            throw new IllegalArgumentException("该流程已有运行记录，不能删除");
        }
        String deployment = (String) d.get("deployment_id");
        if (deployment != null) {
            repository.deleteDeployment(deployment);
        }
        jdbc.sql("DELETE FROM wf_definition WHERE id=:id").param("id", id).update();
        log.info("删除流程定义完成 id={} deploymentId={}", id, deployment);
        return ApiResponse.ok();
    }

    /**
     * 发起流程实例并写入业务变量。
     */
    @Operation(summary = "发起 Flowable 流程实例")
    @PostMapping("/instances")
    @PreAuthorize("hasAuthority('workflow:list')")
    ApiResponse<?> start(@Valid @RequestBody StartReq q, Authentication a) {
        var d = definition(q.definitionId());
        if (!Boolean.TRUE.equals(d.get("enabled"))) {
            throw new IllegalArgumentException("流程已停用");
        }
        String pd = (String) d.get("process_definition_id");
        if (pd == null) {
            throw new IllegalArgumentException("流程尚未发布");
        }
        var vars = new LinkedHashMap<String, Object>();
        if (q.businessData() != null) {
            vars.putAll(q.businessData());
        }
        vars.put("businessTitle", q.businessTitle());
        vars.put("starterUsername", a.getName());
        // 设置发起人，便于 Flowable 历史查询按 startedBy 过滤
        identity.setAuthenticatedUserId(a.getName());
        try {
            var p = runtime.startProcessInstanceById(pd, q.businessTitle(), vars);
            log.info("发起流程实例成功 instanceId={} definitionId={} processKey={} title={} user={}",
                    p.getId(), q.definitionId(), d.get("process_key"), q.businessTitle(), a.getName());
            return ApiResponse.ok(Map.of("id", p.getId(), "processDefinitionId", pd));
        } catch (RuntimeException e) {
            log.error("发起流程实例失败 definitionId={} title={} user={}: {}",
                    q.definitionId(), q.businessTitle(), a.getName(), e.getMessage(), e);
            throw e;
        } finally {
            identity.setAuthenticatedUserId(null);
        }
    }

    /**
     * 查询流程实例：管理员看全部，普通用户仅看自己发起的实例。
     */
    @Operation(summary = "查询 Flowable 流程实例")
    @GetMapping("/instances")
    @PreAuthorize("hasAuthority('workflow:list')")
    ApiResponse<?> instances(Authentication a) {
        var query = history.createHistoricProcessInstanceQuery().includeProcessVariables()
                .orderByProcessInstanceStartTime().desc();
        List<HistoricProcessInstance> list = isAdmin(a) ? query.list() : query.startedBy(a.getName()).list();
        List<Map<String, Object>> out = new ArrayList<>();
        for (var p : list) {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", p.getId());
            m.put("business_title", p.getProcessVariables().getOrDefault("businessTitle", p.getBusinessKey()));
            m.put("definition_name", definitionName(p.getProcessDefinitionId()));
            m.put("starter_username", p.getStartUserId());
            Task current = tasks.createTaskQuery().processInstanceId(p.getId()).singleResult();
            m.put("current_node_name", current == null ? null : current.getName());
            // 未结束为 RUNNING，驳回以 REJECTED 前缀作为删除原因
            m.put("status", p.getEndTime() == null ? "RUNNING"
                    : p.getDeleteReason() != null && p.getDeleteReason().startsWith("REJECTED")
                    ? "REJECTED" : "APPROVED");
            m.put("started_at", p.getStartTime());
            m.put("finished_at", p.getEndTime());
            out.add(m);
        }
        return ApiResponse.ok(out);
    }

    /**
     * 查询待办任务：管理员看全部，普通用户看候选或指派给自己的任务。
     */
    @Operation(summary = "查询 Flowable 待办任务")
    @GetMapping("/tasks")
    @PreAuthorize("hasAuthority('workflow:task')")
    ApiResponse<?> taskList(Authentication a, @RequestParam(defaultValue = "PENDING") String status) {
        var query = tasks.createTaskQuery().includeProcessVariables().orderByTaskCreateTime().desc();
        List<Task> list = isAdmin(a) ? query.list() : query.taskCandidateOrAssigned(a.getName()).list();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Task t : list) {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", t.getId());
            m.put("instance_id", t.getProcessInstanceId());
            m.put("business_title", t.getProcessVariables().get("businessTitle"));
            m.put("definition_name", definitionName(t.getProcessDefinitionId()));
            m.put("node_name", t.getName());
            m.put("starter_username", t.getProcessVariables().get("starterUsername"));
            m.put("assignee_username", t.getAssignee());
            m.put("status", "PENDING");
            m.put("created_at", t.getCreateTime());
            out.add(m);
        }
        return ApiResponse.ok(out);
    }

    /**
     * 处理审批任务：APPROVE 完成节点，REJECT 驳回并终止流程实例。
     */
    @Operation(summary = "完成或驳回 Flowable 审批任务")
    @PostMapping("/tasks/{id}/handle")
    @PreAuthorize("hasAuthority('workflow:task')")
    ApiResponse<?> handle(@PathVariable String id, @Valid @RequestBody HandleReq q, Authentication a) {
        Task t = tasks.createTaskQuery().taskId(id).singleResult();
        if (t == null) {
            throw new IllegalArgumentException("任务不存在或已经处理");
        }
        if (!isAdmin(a) && !a.getName().equals(t.getAssignee())) {
            throw new IllegalArgumentException("无权处理该任务");
        }
        if (q.comment() != null && !q.comment().isBlank()) {
            tasks.addComment(id, t.getProcessInstanceId(), q.comment());
        }
        if ("APPROVE".equalsIgnoreCase(q.action())) {
            tasks.complete(id, Map.of("approved", true, "lastApprover", a.getName()));
            log.info("审批通过 taskId={} instanceId={} node={} user={} comment={}",
                    id, t.getProcessInstanceId(), t.getName(), a.getName(), q.comment());
        } else if ("REJECT".equalsIgnoreCase(q.action())) {
            runtime.deleteProcessInstance(t.getProcessInstanceId(),
                    "REJECTED:" + Optional.ofNullable(q.comment()).orElse(""));
            log.info("审批驳回 taskId={} instanceId={} node={} user={} comment={}",
                    id, t.getProcessInstanceId(), t.getName(), a.getName(), q.comment());
        } else {
            log.warn("审批动作不合法 taskId={} action={} user={}", id, q.action(), a.getName());
            throw new IllegalArgumentException("审批动作不正确");
        }
        return ApiResponse.ok();
    }

    /**
     * 生成 BPMN XML 并部署到 Flowable，回写部署与流程定义 ID。
     */
    private void deploy(long id, DefinitionReq q) {
        String xml = bpmn(q);
        Deployment deployment = repository.createDeployment()
                .name(q.name()).key(q.processKey())
                .addBytes(q.processKey() + ".bpmn20.xml", xml.getBytes(StandardCharsets.UTF_8))
                .deploy();
        ProcessDefinition pd = repository.createProcessDefinitionQuery()
                .deploymentId(deployment.getId()).singleResult();
        jdbc.sql("UPDATE wf_definition SET bpmn_xml=:x,deployment_id=:d,process_definition_id=:p WHERE id=:id")
                .param("x", xml).param("d", deployment.getId()).param("p", pd.getId()).param("id", id).update();
        log.debug("流程已部署到 Flowable id={} deploymentId={} processDefinitionId={}",
                id, deployment.getId(), pd.getId());
    }

    /**
     * 校验并规范化 BPMN XML；未提供时按节点列表自动生成线性流程。
     */
    private String bpmn(DefinitionReq q) {
        if (q.bpmnXml() == null || q.bpmnXml().isBlank()) {
            return legacyBpmn(q);
        }
        if (!q.processKey().matches("[A-Za-z_][A-Za-z0-9_-]*")) {
            throw new IllegalArgumentException("流程标识只能包含字母、数字、下划线和中划线，且不能以数字开头");
        }
        try {
            // 禁用 DTD 与外部实体，防止 XXE 注入
            XMLInputFactory factory = XMLInputFactory.newFactory();
            factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
            factory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
            BpmnXMLConverter converter = new BpmnXMLConverter();
            BpmnModel model = converter.convertToBpmnModel(
                    factory.createXMLStreamReader(new StringReader(q.bpmnXml())));
            var process = model.getMainProcess();
            if (process == null) {
                throw new IllegalArgumentException("未找到可执行流程");
            }
            if (process.findFlowElementsOfType(UserTask.class).isEmpty()) {
                throw new IllegalArgumentException("流程中至少需要一个用户审批任务");
            }
            process.setId(q.processKey());
            process.setName(q.name());
            process.setExecutable(true);
            model.setTargetNamespace("http://finsight.local/workflow");
            return new String(converter.convertToXML(model), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("BPMN 流程校验解析异常 processKey={}: {}", q.processKey(), e.getMessage(), e);
            throw new IllegalArgumentException("BPMN 流程校验失败：" + e.getMessage());
        }
    }

    /**
     * 按节点列表拼接“开始 -> 用户任务链 -> 结束”的线性 BPMN XML。
     */
    private String legacyBpmn(DefinitionReq q) {
        StringBuilder x = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><definitions "
                + "xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" "
                + "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" "
                + "xmlns:flowable=\"http://flowable.org/bpmn\" "
                + "targetNamespace=\"http://finsight.local/workflow\"><process id=\"")
                .append(esc(q.processKey())).append("\" name=\"").append(esc(q.name()))
                .append("\" isExecutable=\"true\"><startEvent id=\"start\" name=\"发起人\"/>");
        String previous = "start";
        for (int i = 0; i < q.nodes().size(); i++) {
            NodeReq n = q.nodes().get(i);
            String node = "task_" + (i + 1);
            x.append("<userTask id=\"").append(node).append("\" name=\"").append(esc(n.name()))
                    .append("\" flowable:assignee=\"").append(esc(n.assignee()))
                    .append("\"/><sequenceFlow id=\"flow_").append(i).append("\" sourceRef=\"")
                    .append(previous).append("\" targetRef=\"").append(node).append("\"/>");
            previous = node;
        }
        x.append("<endEvent id=\"end\" name=\"流程结束\"/><sequenceFlow id=\"flow_end\" sourceRef=\"")
                .append(previous).append("\" targetRef=\"end\"/></process></definitions>");
        return x.toString();
    }

    /**
     * 读取流程定义记录，不存在时抛出业务异常。
     */
    private Map<String, Object> definition(long id) {
        var rows = jdbc.sql("SELECT * FROM wf_definition WHERE id=:id").param("id", id).query().listOfRows();
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("流程定义不存在");
        }
        return rows.getFirst();
    }

    /**
     * 根据流程定义 ID 查询流程名称，查不到时返回 "-"。
     */
    private String definitionName(String processDefinitionId) {
        ProcessDefinition p = repository.createProcessDefinitionQuery()
                .processDefinitionId(processDefinitionId).singleResult();
        return p == null ? "-" : p.getName();
    }

    /**
     * 将 JSON 字符串反序列化为 Map 列表。
     */
    private List<Map<String, Object>> parse(String value) {
        try {
            return mapper.readValue(value, new TypeReference<>() {
            });
        } catch (Exception e) {
            log.warn("解析流程节点 JSON 失败，返回空列表: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 将对象序列化为 JSON 字符串。
     */
    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            log.warn("序列化流程数据失败: {}", e.getMessage());
            throw new IllegalArgumentException("数据格式错误");
        }
    }

    /**
     * 转义 XML 属性中的特殊字符。
     */
    private String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("\"", "&quot;")
                .replace("<", "&lt;").replace(">", "&gt;");
    }

    /**
     * 根据当前登录用户名获取用户 ID。
     */
    private long uid(Authentication a) {
        return jdbc.sql("SELECT id FROM sys_user WHERE username=:u").param("u", a.getName())
                .query(Long.class).single();
    }

    /**
     * 判断当前用户是否为超级管理员。
     */
    private boolean isAdmin(Authentication a) {
        return a.getAuthorities().stream().anyMatch(x -> x.getAuthority().equals("ROLE_SUPER_ADMIN"));
    }

}
