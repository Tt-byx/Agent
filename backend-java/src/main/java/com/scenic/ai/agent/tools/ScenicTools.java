package com.scenic.ai.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ai.integration.TicketGateway;
import com.scenic.ai.spot.SpotScheduleService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P5 · 景区智能导游的工具集（5 个）。
 *
 * 设计原则：
 *   1. **description 写「什么时候调用」而不只是「这是干什么的」** —— 模型靠它做工具选择，
 *      写清触发场景的命中率明显更高。
 *   2. **参数接受中文取值** —— 实测 deepseek-flash 会填「成人」而不是枚举名，description 里
 *      必须把中文可选项列全，实现里再做归一化兜底。
 *   3. **每个工具都打 INFO 日志** —— 这是验证「模型选对了工具、填对了参数」的直接证据。
 *   4. 工具只做「模型自己算不出来」的事：实时数据、精确计算、规则组合、时间相关判断。
 */
@Component
@Slf4j
public class ScenicTools {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    /** 场次唯一数据源（方案 §3.5）：不再在本类里硬编码任何场次时刻 */
    private final SpotScheduleService schedule;
    /** 门票价格一律从票务网关取，工具层不自己发明票价 */
    private final TicketGateway ticketGateway;

    public ScenicTools(SpotScheduleService schedule, TicketGateway ticketGateway) {
        this.schedule = schedule;
        this.ticketGateway = ticketGateway;
    }

    /** 支持的城市（Open-Meteo 需要经纬度） */
    private static final Map<String, double[]> CITY_COORDS = Map.of(
            "无锡", new double[]{31.4912, 120.3119},
            "上海", new double[]{31.2304, 121.4737},
            "南京", new double[]{32.0603, 118.7969},
            "苏州", new double[]{31.2989, 120.5853},
            "杭州", new double[]{30.2741, 120.1551},
            "北京", new double[]{39.9042, 116.4074}
    );

    // ============================================================
    // 工具 1：实时天气
    // ============================================================

    @Tool("查询指定城市的实时天气，返回温度、天气状况、湿度和风力，并给出出行建议。"
            + "当游客询问天气怎么样、要不要带伞、穿什么衣服、适不适合出门时调用。")
    public String queryWeather(@P("城市名称，例如：无锡、上海、苏州") String city) {
        String normalized = city == null ? "" : city.replace("市", "").strip();
        double[] coords = CITY_COORDS.get(normalized);
        if (coords == null) {
            String result = "暂不支持查询「" + city + "」的天气，目前支持："
                    + String.join("、", CITY_COORDS.keySet()) + "。";
            log.info("[TOOL] queryWeather(city={}) -> {}", city, result);
            return result;
        }

        String result;
        try {
            String url = String.format(
                    "https://api.open-meteo.com/v1/forecast?latitude=%s&longitude=%s"
                            + "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m",
                    coords[0], coords[1]);

            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                JsonNode current = objectMapper.readTree(response.body()).path("current");
                double temp = current.path("temperature_2m").asDouble();
                int humidity = current.path("relative_humidity_2m").asInt();
                double wind = current.path("wind_speed_10m").asDouble();
                String condition = weatherCodeToText(current.path("weather_code").asInt());

                result = String.format("%s当前天气：%s，气温 %.1f℃，湿度 %d%%，风速 %.1f km/h。%s",
                        normalized, condition, temp, humidity, wind, travelAdvice(condition, temp));
            } else {
                result = normalized + "的天气数据暂时获取不到（接口返回 " + response.statusCode() + "）。";
            }
        } catch (Exception e) {
            log.warn("天气接口调用失败: {}", e.getMessage());
            result = normalized + "的实时天气暂时查询不到，请以天气预报为准。";
        }

        log.info("[TOOL] queryWeather(city={}) -> {}", city, result);
        return result;
    }

    private String weatherCodeToText(int code) {
        if (code == 0) return "晴";
        if (code <= 3) return "多云";
        if (code <= 48) return "有雾";
        if (code <= 57) return "毛毛雨";
        if (code <= 67) return "有雨";
        if (code <= 77) return "有雪";
        if (code <= 82) return "阵雨";
        return "雷雨";
    }

    private String travelAdvice(String condition, double temp) {
        if (condition.contains("雨")) {
            return "建议携带雨具，景区多为户外步行路段。";
        }
        if (temp >= 32) {
            return "气温较高，注意防晒补水，建议上午或傍晚游览。";
        }
        if (temp <= 5) {
            return "气温较低，注意保暖，建议穿厚外套。";
        }
        return "天气适合户外游览。";
    }

    // ============================================================
    // 工具 2：门票价格计算
    // ============================================================

    @Tool("计算景区门票总价，仅用于询价。根据游客类型和人数算出应付金额，并说明优惠依据。"
            + "当游客只是询问门票多少钱、我们有几个人要花多少钱、有没有优惠时调用。"
            + "注意：本工具不产生订单。游客要订票、买票、预约门票时，必须改用 previewTicketOrder，"
            + "不要用本工具代替订票。"
            + "票价规则：成人票210元；半价票105元（6-18周岁未成年人、全日制本科及以下学生、60-69周岁老人）；"
            + "免票0元（6周岁以下或1.4米以下儿童、70周岁以上老人、现役军人、残疾人）。")
    public String calculateTicketPrice(
            @P("游客类型，可取：成人、学生、老人、儿童、军人或残疾人") String visitorType,
            @P("人数，正整数，例如 3") int count) {
        if (count <= 0) {
            return "人数需要是正整数。";
        }

        String type = visitorType == null ? "成人" : visitorType.strip();
        int unitPrice;
        String basis;

        if (type.contains("成人")) {
            unitPrice = 210;
            basis = "成人票210元（18周岁以上）";
        } else if (type.contains("学生") || type.contains("未成年")) {
            unitPrice = 105;
            basis = "半价票105元（6-18周岁未成年人、全日制本科及以下学生）";
        } else if (type.contains("老人") || type.contains("老年")) {
            unitPrice = 105;
            basis = "半价票105元（60-69周岁老人；70周岁以上属免票范围）";
        } else if (type.contains("儿童") || type.contains("小孩")) {
            unitPrice = 0;
            basis = "免票（6周岁以下或1.4米以下儿童）";
        } else if (type.contains("军人") || type.contains("残疾")) {
            unitPrice = 0;
            basis = "免票（现役军人、残疾人）";
        } else {
            unitPrice = 210;
            basis = "按成人票210元估算（未识别到「" + type + "」对应的优惠类型）";
        }

        int total = unitPrice * count;
        String result = String.format("%s %d 人：%s，合计 %d 元。", type, count, basis, total);
        if (unitPrice > 0) {
            result += "另外网购联票 225 元含门票 + 观光车（无限次乘坐），人多时更划算。";
        }

        log.info("[TOOL] calculateTicketPrice(type={}, count={}) -> {}", visitorType, count, result);
        return result;
    }

    // ============================================================
    // 工具 3：下一场演出时间（依赖当前时间 + 唯一场次源）
    // ============================================================

    @Tool("查询景区演出的下一场开始时间（基于当前时间实时计算），返回剩余等待时长。"
            + "可查询的演出：九龙灌浴、吉祥愿。"
            + "当游客询问表演什么时候开始、几点有演出、现在过去还赶不赶得上时调用。")
    public String getNextShowTime(@P("演出名称，可取：九龙灌浴 或 吉祥愿") String showName) {
        // 2026-12-10 · 场次改读 spot-schedule.yml（方案 §3.5）：
        // 原来这里硬编码了 10:00/11:30/13:30/15:00，与前端景区 Tab、与现场公告三份互相矛盾，
        // 观众在页面看到 08:00、回头问导游听到 10:00 就当场露馅。
        // 现在本工具与 GET /api/spot/shows 读同一份数据，且平日/周末/停演规则也来自那份配置。
        String canonical = schedule.canonicalName(showName);
        if (canonical == null) {
            String result = "没有找到「" + showName + "」的演出信息，目前可查询："
                    + String.join("、", schedule.names()) + "。";
            log.info("[TOOL] getNextShowTime(name={}) -> {}", showName, result);
            return result;
        }

        LocalDate today = LocalDate.now();
        LocalTime now = LocalTime.now();
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("HH:mm");
        List<LocalTime> times = schedule.openTimesOf(canonical, today);

        String result;
        if (times.isEmpty()) {
            // 停演日（周末限定撞上平日 / 周一维护）要说清「今天没有」，而不是硬报一个不存在的场次
            result = String.format("%s 今天没有场次（当日停演），现在时间是 %s，可以安排明天再看。",
                    canonical, now.format(fmt));
        } else {
            StringBuilder scheduleText = new StringBuilder(times.get(0).format(fmt));
            for (int i = 1; i < times.size(); i++) {
                scheduleText.append("、").append(times.get(i).format(fmt));
            }
            LocalTime next = times.stream().filter(time -> time.isAfter(now)).findFirst().orElse(null);
            if (next == null) {
                result = String.format("%s 今天的场次（%s）都已经结束了。现在时间是 %s，可以安排明天再看。",
                        canonical, scheduleText, now.format(fmt));
            } else {
                long minutes = Duration.between(now, next).toMinutes();
                result = String.format("%s 今天还有 %d 场（%s）。现在 %s，下一场是 %s，还有约 %d 分钟。",
                        canonical, times.size(), scheduleText, now.format(fmt),
                        next.format(fmt), minutes);
            }
        }

        // 游客/模型都还会说旧名：《吉祥颂》2026-01-20 起停演，由《吉祥愿》接替。
        // 只「查不到」等于把知识过时这件事丢给游客扛；认下旧名、答新场次、顺带说明改名才是服务
        String asked = showName == null ? "" : showName.strip();
        if (!canonical.equals(asked) && asked.contains("吉祥颂")) {
            result += "（《吉祥颂》2026 年 1 月起已停演，现在演的是《吉祥愿》）";
        }
        log.info("[TOOL] getNextShowTime(name={}) -> {}", showName, result);
        return result;
    }

    // ============================================================
    // 工具 4：路线推荐（规则组合）
    // ============================================================

    @Tool("根据游客的兴趣偏好、可用时长和同行人群，组合推荐一条具体的游览路线（含游览顺序与重点）。"
            + "当游客要求推荐路线、帮忙规划行程、问「怎么玩」「带小孩怎么走」时调用。"
            + "注意：这是基于规则的行程编排，与知识库里的固定路线介绍不同。")
    public String recommendRoute(
            @P("兴趣偏好，可取：历史文化、自然风光、亲子、摄影、美食禅意") String interest,
            @P("可用时长，可取：2小时、半天、全天") String duration,
            @P("同行人群，可取：独自、情侣、带小孩、带老人、朋友结伴") String companion) {

        String it = interest == null ? "历史文化" : interest.strip();
        String du = duration == null ? "半天" : duration.strip();
        String cp = companion == null ? "独自" : companion.strip();

        StringBuilder route = new StringBuilder();
        route.append(cp).append("、").append(du).append("、").append(it).append("偏好，推荐这样走：");

        // 核心节点顺序
        if (it.contains("亲子") || cp.contains("小孩")) {
            route.append("南门入园 → 九龙灌浴（看表演）→ 佛手广场（摸天下第一掌）→ 百子戏弥勒 → 梵宫 → 出口。");
        } else if (it.contains("摄影")) {
            route.append("南门入园 → 灵山大照壁（湖光壁影）→ 菩提大道 → 九龙灌浴 → 灵山大佛登顶俯瞰太湖 → 梵宫 → 出口。");
        } else if (it.contains("自然")) {
            route.append("南门入园 → 佛足坛 → 九龙灌浴 → 菩提大道（太湖风光）→ 灵山大佛登顶 → 曼飞龙塔 → 灵山精舍 → 出口。");
        } else if (it.contains("美食") || it.contains("禅意")) {
            route.append("南门入园 → 五明桥 → 祥符禅寺（撞钟祈福）→ 灵山大佛 → 梵宫 → 灵山精舍（素斋）→ 出口。");
        } else {
            route.append("南门入园 → 灵山大照壁 → 佛手广场 → 祥符禅寺 → 灵山大佛 → 灵山梵宫 → 五印坛城 → 出口。");
        }

        // 时长调整
        if (du.contains("2")) {
            route.append(" 时间只有 2 小时，建议只保留灵山大佛 + 灵山梵宫两个核心点，九龙灌浴看最近一场就走。");
        } else if (du.contains("全天")) {
            route.append(" 全天时间充裕，可以把五印坛城、曼飞龙塔、灵山精舍都走完，中午在梵宫用素斋。");
        } else {
            route.append(" 半天时间建议保留 4-5 个核心点，中途在菩提大道歇脚。");
        }

        // 人群提示
        if (cp.contains("老人")) {
            route.append(" 有老人同行：景区步道较长，建议买观光车联票（225元），并避开 216 级登云道，改走平缓路线。");
        } else if (cp.contains("小孩")) {
            route.append(" 带孩子注意：九龙灌浴的喷泉表演和百子戏弥勒最受欢迎，建议提前 10 分钟占位。");
        } else if (cp.contains("情侣")) {
            route.append(" 两个人推荐傍晚去大佛平台看太湖日落，光线最好。");
        }

        String result = route.toString();
        log.info("[TOOL] recommendRoute(interest={}, duration={}, companion={}) -> {}",
                interest, duration, companion, result);
        return result;
    }

    // ============================================================
    // 工具 5：景点实时状态与拥挤度
    // ============================================================

    private static final Map<String, String> SPOT_NOTES = Map.of(
            "灵山大佛", "露天区域，可登顶抱佛脚；216级登云道较耗体力。",
            "灵山梵宫", "室内场馆，部分区域禁止拍照；圣坛演出需提前入场。",
            "九龙灌浴", "露天动态景观，表演场次固定，结束后可在两侧接祈福圣水。",
            "五印坛城", "室内为主，转经廊可亲手转动经筒；建议顺时针右绕。",
            "祥符禅寺", "千年古刹，有千年银杏与六角古井；可参与撞钟祈福。"
    );

    @Tool("查询指定景点的当前开放状态、拥挤度预估和参观注意事项。"
            + "当游客询问某个景点现在能不能去、人多不多、要不要排队、有什么要注意的时调用。")
    public String checkSpotStatus(@P("景点名称，例如：灵山大佛、灵山梵宫、九龙灌浴") String spotName) {
        String name = spotName == null ? "" : spotName.strip();

        String matched = null;
        for (String key : SPOT_NOTES.keySet()) {
            if (name.contains(key) || key.contains(name)) {
                matched = key;
                break;
            }
        }
        if (matched == null) {
            String result = "没有查到「" + name + "」的实时状态，目前可查询：" + String.join("、", SPOT_NOTES.keySet()) + "。";
            log.info("[TOOL] checkSpotStatus(name={}) -> {}", spotName, result);
            return result;
        }

        LocalTime now = LocalTime.now();
        DayOfWeek day = LocalDate.now().getDayOfWeek();
        boolean weekend = day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY;

        int hour = now.getHour();
        String crowd;
        if (hour < 9) {
            crowd = "当前游客很少（开园前后），适合安静参观与拍照";
        } else if (hour < 11) {
            crowd = "当前游客较多（上午高峰），建议错峰";
        } else if (hour < 14) {
            crowd = "当前游客很多（午间高峰），热门点位可能需要排队";
        } else if (hour < 17) {
            crowd = weekend ? "当前游客较多（周末下午）" : "当前游客中等（下午时段），相对舒适";
        } else {
            crowd = "当前游客较少（临近闭园）";
        }

        String result = String.format("%s：正常开放。%s%s。注意事项：%s",
                matched, crowd, weekend ? "，今天是周末" : "", SPOT_NOTES.get(matched));

        log.info("[TOOL] checkSpotStatus(name={}) -> {}", spotName, result);
        return result;
    }

    // ============================================================
    // 工具 6：票型组合优化（方案 §6.3-S05）
    // ============================================================
    //
    // 为什么这个工具值：calculateTicketPrice 只能算「单一票种 × 人数」，
    // 但灵山的优惠是**按人分档**的（70 岁免票、学生半价、成人全价）。
    // 「我们三个人，一个 70 岁老人、一个学生、一个成人，怎么买最划算」是游客真实会问、
    // 而单票种工具答不上来的问题 —— 它要么让模型自己乘，要么干脆答错。
    // 纯计算 + 复用现有票价，不需要新网关，是本轮性价比最高的一条。

    /** 免票临界年龄：70 周岁以上免票，60-69 周岁半价 */
    private static final int FREE_SENIOR_AGE = 70;
    /** 一次最多算多少人：与订票工具的上限保持一致，避免模型拿一串「20 个成人 20 个学生」灌进来 */
    private static final int MAX_PEOPLE = 20;

    /** 人数构成的解析结果：category -> 人数 */
    private record PeoplePlan(Map<String, Integer> counts) {
        int total() {
            return counts.values().stream().mapToInt(Integer::intValue).sum();
        }
    }

    /** 类别 → 对游客的称呼（卡片上的 label） */
    private static final Map<String, String> CATEGORY_LABEL = Map.of(
            "adult", "成人",
            "student", "学生",
            "senior", "60-69 岁老人",
            "senior70", "70 岁以上老人",
            "child", "儿童",
            "military", "军人/残疾人"
    );

    /** 类别顺序：卡片按这个顺序列，成人永远在最前面，读起来才像人给的方案 */
    private static final List<String> CATEGORY_ORDER =
            List.of("adult", "student", "senior", "senior70", "child", "military");

    @Tool("按同行人的构成算出最划算的门票组合：逐类计价，并给出「比全部买成人票省多少钱」。"
            + "当游客问「我们几个人怎么买最划算」「有老人小孩怎么买票」「这样买能省多少」时调用。"
            + "本工具只询价、不产生订单；游客要订票时必须改用 previewTicketOrder。")
    public String calculateOptimalTicketPlan(
            @P("同行人构成，例如：2 成人、1 学生、1 位 70 岁老人") String people) {

        PeoplePlan plan = parsePeople(people);
        if (plan == null || plan.counts().isEmpty()) {
            // 解析失败不猜：猜错人数会直接算出一个错的总价，比「再问一句」糟得多
            String retry = "我没太听清同行人的构成，能再说一下吗？例如「2 个成人、1 个学生、1 位 70 岁老人」。";
            log.info("[TOOL] calculateOptimalTicketPlan(people={}) -> 解析失败", people);
            return retry;
        }
        if (plan.total() > MAX_PEOPLE) {
            String tooMany = "一次最多帮你算 " + MAX_PEOPLE + " 人以内，当前是 "
                    + plan.total() + " 人。可以分几批问。";
            log.info("[TOOL] calculateOptimalTicketPlan(people={}) -> {}", people, tooMany);
            return tooMany;
        }

        LocalDate date = LocalDate.now();
        // 逐类向票务网关询价：票价只在一个地方定义（TicketGateway），
        // 工具层再抄一份 210/105 就会在下次调价时抄漏
        int adultPrice = quoteUnitPrice("adult", date);
        Map<String, Integer> unitPrice = new LinkedHashMap<>();
        for (String category : CATEGORY_ORDER) {
            if (!plan.counts().containsKey(category)) {
                continue;
            }
            unitPrice.put(category, switch (category) {
                case "adult" -> adultPrice;
                case "student" -> quoteUnitPrice("student", date);
                case "senior" -> quoteUnitPrice("senior", date);
                case "child" -> quoteUnitPrice("child", date);
                case "military" -> quoteUnitPrice("military", date);
                // 70 岁以上免票：票务网关的 visitorType 只有五档（adult/student/senior/
                // child/military），**没有「70 岁以上」这一档** —— 真实系统里 70 岁以上
                // 刷身份证直接入园、根本不生成票，所以这里按免票政策计 0 元，
                // 而不是硬塞一个「看起来像免票」的类型去问一个不相干的报价
                case "senior70" -> 0;
                default -> adultPrice;
            });
        }

        List<Map<String, Object>> lines = new ArrayList<>();
        int total = 0;
        for (String category : CATEGORY_ORDER) {
            Integer count = plan.counts().get(category);
            if (count == null || count <= 0) {
                continue;
            }
            int price = unitPrice.getOrDefault(category, 0);
            int subtotal = price * count;
            total += subtotal;

            Map<String, Object> line = new LinkedHashMap<>();
            line.put("label", CATEGORY_LABEL.get(category));
            line.put("count", count);
            line.put("unitPrice", price);
            line.put("subtotal", subtotal);
            line.put("note", priceNote(category, price));
            lines.add(line);
        }

        // 对照基准：所有人都按成人票买 = 人数 × 成人单价。这才是游客心里的默认方案
        int baselineTotal = plan.total() * adultPrice;
        int saving = Math.max(0, baselineTotal - total);

        List<String> notes = new ArrayList<>();
        notes.add("70 岁以上老人凭身份证免票");
        notes.add("身高 1.4 米以下儿童免票");
        if (plan.counts().containsKey("student")) {
            notes.add("学生需持有效学生证；6-18 周岁未成年人同样按半价");
        }
        if (plan.counts().containsKey("senior")) {
            notes.add("60-69 周岁老人凭身份证享半价");
        }
        if (plan.counts().containsKey("military")) {
            notes.add("现役军人、残疾人凭有效证件免票");
        }
        notes.add("每位成人可免票携带一名 1.4 米以下儿童（以现场公告为准）");

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("lines", lines);
        data.put("total", total);
        data.put("baselineTotal", baselineTotal);
        data.put("saving", saving);
        data.put("notes", notes);

        StringBuilder text = new StringBuilder();
        text.append("按「").append(describePlan(plan.counts())).append("」这个构成，最划算的买法是：");
        for (Map<String, Object> line : lines) {
            text.append(line.get("label")).append(" × ").append(line.get("count"))
                    .append("（¥").append(line.get("subtotal")).append("）").append("、");
        }
        text.setLength(text.length() - 1);   // 去掉末尾多余的顿号
        text.append("，合计 ¥").append(total).append("。");
        if (saving > 0) {
            text.append("如果全部按成人票买要 ¥").append(baselineTotal)
                    .append("，这样买省 ¥").append(saving).append("。");
        } else {
            text.append("全部按成人票买也是这个价，没有更省的组合。");
        }
        text.append("提醒：70 岁以上老人凭身份证免票，1.4 米以下儿童免票。");

        log.info("[TOOL] calculateOptimalTicketPlan(people={}) -> total={} baseline={} saving={}",
                people, total, baselineTotal, saving);
        return ToolCards.withCard(text.toString(), "ticket_plan", data);
    }

    /** 向票务网关询单价（复用真实票价，工具层不硬编码价格） */
    private int quoteUnitPrice(String visitorType, LocalDate date) {
        return ticketGateway.quote(new TicketGateway.QuoteRequest(visitorType, 1, date)).unitPrice();
    }

    /** 把类别计数写成「2 成人、1 学生」——直接拼 Map 会吐 {@code {adult=2}} 这种机器格式 */
    private String describePlan(Map<String, Integer> counts) {
        StringBuilder description = new StringBuilder();
        for (String category : CATEGORY_ORDER) {
            Integer count = counts.get(category);
            if (count == null || count <= 0) {
                continue;
            }
            if (description.length() > 0) {
                description.append("、");
            }
            description.append(count).append(" ").append(CATEGORY_LABEL.get(category));
        }
        return description.toString();
    }

    /** 卡片每行的说明：为什么是这个价 */
    private String priceNote(String category, int price) {
        return switch (category) {
            case "adult" -> "成人票 " + price + " 元";
            case "student" -> "学生/未成年人半价票 " + price + " 元";
            case "senior" -> "60-69 周岁老人半价票 " + price + " 元";
            case "senior70" -> "70 岁以上免票（需带身份证）";
            case "child" -> "身高 1.4 米以下 / 6 周岁以下免票";
            case "military" -> "现役军人、残疾人凭有效证件免票";
            default -> "按成人票 " + price + " 元计";
        };
    }

    /** 「70 岁老人」这类带年龄的老人：人数取前面那个量词，年龄决定免票还是半价 */
    private static final Pattern AGE_SENIOR = Pattern.compile(
            "(\\d{1,3})\\s*(?:周岁|岁)(?:以上|以下)?(?:的)?\\s*(?:老人|老年|长者)");
    /** 「2 成人 / 两个大人 / 3 位学生」 */
    private static final Pattern COUNTED_TYPE = Pattern.compile(
            "(\\d+|[一二两三四五六七八九十]+)\\s*(?:位|个|名|人)?\\s*"
                    + "(成人|大人|学生|未成年|儿童|小孩|孩子|军人|残疾|老人|老年|长者)");
    /** 「带老人」「有学生」这种没写人数的说法：人数按 1 算，总比答「听不清」强 */
    private static final Pattern BARE_TYPE = Pattern.compile(
            "(成人|大人|学生|未成年|儿童|小孩|孩子|军人|残疾|老人|老年|长者)");
    /** 紧挨在年龄前的人数量词，例如「1 位 70 岁老人」里的「1 位」 */
    private static final Pattern COUNT_BEFORE = Pattern.compile(
            "(\\d+|[一二两三四五六七八九十]+)\\s*(?:位|个|名|人)$");

    /**
     * 解析中文人数构成。
     *
     * <p>为什么分两轮：{@code 「1 位 70 岁老人」} 里的 {@code 70} 是**年龄**不是人数，
     * 如果只有「数字 + 类型」这一条规则，它会被解析成「70 个老人」——
     * 这是这类中文解析最容易踩的坑，而且错了还不报错，只是算出一个离谱的总价。
     * 所以先摘掉带年龄的老人段，再对剩下的部分按「数量 + 类型」扫。
     *
     * @return 解析结果；一个字都没认出来时返回 {@code null}
     */
    private PeoplePlan parsePeople(String people) {
        if (people == null || people.isBlank()) {
            return null;
        }
        // 归一化分隔符：中英文逗号顿号分号、「和」、加号都当分隔，之后统一成顿号
        String text = people.replace("，", "、").replace(",", "、")
                .replace("；", "、").replace(";", "、")
                .replace("/", "、").replace("和", "、").replace("+", "、")
                .replace("＋", "、").replace(" ", "").replace("　", "");
        // 末尾补一个顿号，让「$」锚定的正则也能匹配到最后一个词
        text = text + "、";

        Map<String, Integer> counts = new LinkedHashMap<>();

        // 第一轮：带年龄的老人
        Matcher age = AGE_SENIOR.matcher(text);
        StringBuilder rest = new StringBuilder(text);
        while (age.find()) {
            int years = Integer.parseInt(age.group(1));
            int persons = 1;
            // 「1 位 70 岁老人」：人数取年龄前面那个量词，年龄只决定免票还是半价
            int blankFrom = age.start();
            Matcher before = COUNT_BEFORE.matcher(text.substring(0, age.start()));
            if (before.find()) {
                int parsed = toNumber(before.group(1));
                if (parsed > 0) {
                    persons = parsed;
                }
                // 连「1 位」一起抹掉，否则第二轮会把「1 位」当成一个没写类型的数量词
                blankFrom = before.start();
            }
            for (int i = blankFrom; i < age.end(); i++) {
                rest.setCharAt(i, '、');
            }
            String category = years >= FREE_SENIOR_AGE ? "senior70" : "senior";
            counts.merge(category, persons, Integer::sum);
        }

        // 第二轮：数量 + 类型
        String remaining = rest.toString();
        Matcher counted = COUNTED_TYPE.matcher(remaining);
        StringBuilder left = new StringBuilder(remaining);
        while (counted.find()) {
            int persons = toNumber(counted.group(1));
            if (persons <= 0) {
                continue;
            }
            counts.merge(categoryOf(counted.group(2)), persons, Integer::sum);
            for (int i = counted.start(); i < counted.end(); i++) {
                left.setCharAt(i, '、');
            }
        }

        // 第三轮：没写人数的类型词（「带老人」「有学生」），按 1 人算 —— 总比答「听不清」强
        Matcher bare = BARE_TYPE.matcher(left.toString());
        while (bare.find()) {
            counts.merge(categoryOf(bare.group(1)), 1, Integer::sum);
        }

        // 一个字都没认出来（例如只说了「20 人」没说构成）就返回 null，
        // 让调用方回一句「再说一下构成」—— 猜一个默认票种算出来的总价，比不答更误导人
        return counts.isEmpty() ? null : new PeoplePlan(counts);
    }

    /** 类型词 → 类别。顺序有讲究：「未成年」先于「成年人」以外的词，避免被当成人 */
    private String categoryOf(String word) {
        if (word.contains("学生") || word.contains("未成年")) {
            return "student";
        }
        if (word.contains("军人") || word.contains("残疾")) {
            return "military";
        }
        if (word.contains("儿童") || word.contains("小孩") || word.contains("孩子")) {
            return "child";
        }
        if (word.contains("老人") || word.contains("老年") || word.contains("长者")) {
            return "senior";
        }
        return "adult";
    }

    /** 阿拉伯数字直接用；中文数字只处理到 20（「十二」「二十」这类复合写法） */
    private int toNumber(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        String text = value.strip();
        if (text.matches("\\d+")) {
            try {
                return Integer.parseInt(text);
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        Map<Character, Integer> digits = Map.of(
                '一', 1, '二', 2, '两', 2, '三', 3, '四', 4,
                '五', 5, '六', 6, '七', 7, '八', 8, '九', 9);
        if (!text.contains("十")) {
            return digits.getOrDefault(text.charAt(0), 0);
        }
        String[] parts = text.split("十", -1);
        int tens = parts[0].isEmpty() ? 1 : digits.getOrDefault(parts[0].charAt(0), 1);
        int ones = (parts.length > 1 && !parts[1].isEmpty())
                ? digits.getOrDefault(parts[1].charAt(0), 0) : 0;
        return tens * 10 + ones;
    }
}
