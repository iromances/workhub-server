package cn.aslight.workhub.service.im;

import cn.aslight.workhub.model.im.AgentImTaskEntity;

/**
 * 把接下的 IM 任务交给数字员工跑、并把结果交回 IM 的入口（REQ-f28567e3）。连接器（{@link ImTaskService}）只管到接单和对账，
 * 这两步由 T-09 实现；容器里没有实现类时，连接器只记日志、安全跳过，任务停在「已接单」或「已结束」，等有了实现由对账补做。
 *
 * <p>两个方法都必须幂等：同一个任务会在接单成功后被调用一次，对账时也可能再被调用。
 */
public interface ImTaskProcessor {

    /**
     * 发起一轮：组装输入（群上下文、附件）、看全局并发上限、把任务从「已接单」有条件地改成「已发起」后建会话入队，并调 drain() 让它马上开跑。
     * 传入的任务是 ACCEPTED。发起不了（模型解析失败、附件下载失败、已过截止）由实现方收口：向 IM 报失败，把任务记成失败。
     *
     * @return 是否处理过（发起了，或已经收口）；false 表示这次没处理，留给对账再交一次
     */
    boolean start(AgentImTaskEntity task);

    /**
     * 收口：取轮次的最终文本或失败原因，脱敏、截断，交回 IM。传入的任务是三种之一：QUEUED 且轮次已到终态；
     * COMPLETED、FAILED、EXPIRED 还没交回；REPORT_FAILED 交回失败待重试（调用方已按 1、2、5、15 分钟退避）。
     * 交回成功记 REPORTED，失败记 REPORT_FAILED；超过 24 小时放弃并记审计由实现方判断。
     *
     * @return 是否处理过（已交回，或已记成交回失败）；false 表示这次没处理，留给对账再交一次
     */
    boolean settle(AgentImTaskEntity task);
}
