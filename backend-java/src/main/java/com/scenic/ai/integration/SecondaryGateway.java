package com.scenic.ai.integration;

import java.util.List;
import java.util.Optional;

/**
 * 二次消费（园内付费项目）的外部接缝。
 *
 * <p><b>为什么单独一个网关，而不是塞进 {@link TicketGateway}：</b>
 * 门票是「进园的门票」，二消是「园内的钱」—— 观光车、索道、素斋、讲解器、莲花灯、
 * 停车券。两者在真实系统里通常分属票务中台和二消中台，库存、核销方式、退款规则都不同
 * （门票按日配额，二消按场次/按份；门票一票一人，二消一码可多次核销）。
 * 塞进一个接口，{@code HttpTicketGateway} 对接真实票务时会被迫实现一堆它管不了的方法。
 *
 * <h3>「合单 + 一码通」是这个接口存在的全部理由</h3>
 * 游客的真实痛点是：想坐观光车、又想租讲解器、还想买盏莲花灯，于是要排三次队、
 * 扫三次码、付三次钱。这里做两件事：
 * <ol>
 *   <li><b>合单</b>：一次询价把多项目合成一个 {@link Quote}（一个总价、一次支付）；</li>
 *   <li><b>一码通</b>：出单时生成**一个**核销码 {@link Pass#code()}，
 *       每个项目核销时都核这个码，游客全程只需要记住一个码。</li>
 * </ol>
 *
 * <p><b>幂等</b>：同一个 {@code quoteId} 重复 {@link #book} 必须返回同一个 Pass，
 * 否则模型重试一次就给游客多开一张通票。这条约束在 Mock 里是硬实现的，
 * 接真实系统时也必须在对方系统里成立。
 */
public interface SecondaryGateway {

    /** 园内付费项目。price 单位为元，单份价格。 */
    record Item(String itemId, String name, String venue, int price, String note) {}

    /** 询价里的一行：项目 + 份数 + 小计 */
    record Line(String itemId, String name, int price, int qty, int subtotal) {}

    /** 询价结果。{@code unavailable} 放不可售的项目名（售罄/停售），由调用方决定是拦还是提示。 */
    record Quote(String quoteId, String customerKey, List<Line> lines, int totalPrice,
                 List<String> unavailable) {}

    /**
     * 一码通凭证。
     *
     * @param code 核销码：一个码覆盖 {@code lines} 里的所有项目
     */
    record Pass(String passId, String code, String customerKey, List<Line> lines, int totalPrice,
                String status, String createdAt, String validUntil) {}

    /** 请求里的一项：项目 id + 份数 */
    record ItemQty(String itemId, int qty) {}

    List<Item> items();

    Quote quote(String customerKey, List<ItemQty> request);

    Pass book(String quoteId, String customerKey);

    Optional<Pass> findPass(String passId);

    List<Pass> listPasses(String customerKey);

    Pass cancel(String passId, String customerKey, String reason);
}