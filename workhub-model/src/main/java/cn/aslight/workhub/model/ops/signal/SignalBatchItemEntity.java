package cn.aslight.workhub.model.ops.signal;

import java.time.LocalDateTime;

/** 批次包含的事件（REQ-8537152e）。 */
public class SignalBatchItemEntity {
    private Long id;
    private Long batchId;
    private Long incidentId;
    private Integer position;
    private String findingKey;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getBatchId() { return batchId; }
    public void setBatchId(Long batchId) { this.batchId = batchId; }
    public Long getIncidentId() { return incidentId; }
    public void setIncidentId(Long incidentId) { this.incidentId = incidentId; }
    public Integer getPosition() { return position; }
    public void setPosition(Integer position) { this.position = position; }
    public String getFindingKey() { return findingKey; }
    public void setFindingKey(String findingKey) { this.findingKey = findingKey; }
}
