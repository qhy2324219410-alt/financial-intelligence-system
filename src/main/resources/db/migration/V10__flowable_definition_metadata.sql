-- 流程定义表补充 Flowable 引擎元数据字段

ALTER TABLE wf_definition ADD COLUMN bpmn_xml TEXT;
ALTER TABLE wf_definition ADD COLUMN deployment_id VARCHAR(100);
ALTER TABLE wf_definition ADD COLUMN process_definition_id VARCHAR(150);
