package com.scenic.ai.agent.tools;

import com.scenic.ai.integration.DiningGateway;
import com.scenic.ai.spot.SpotScheduleService;
import com.scenic.ai.spot.ParkGraph;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.springframework.stereotype.Component;

import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;

@Component
public class TripPlanner {
    private final SpotScheduleService schedule;
    private final DiningGateway dining;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    public TripPlanner(SpotScheduleService schedule, DiningGateway dining) {
        this.schedule = schedule;
        this.dining = dining;
    }

    public record Request(String date, String start, String end, List<String> stops,
                          int people, boolean slow, boolean rain, boolean lunch) {}
    public record Visit(String name, String start, String end, int walk, String note) {}
    public record Plan(Request request, List<Visit> visits, int walking, String exit, List<String> warnings) {}
    private record Task(String name, int node, int duration, int open, int close,
                        List<Integer> slots, int buffer, String note) {}
    @Tool("按日期、离园时间、演出、素食午餐与步行偏好计算灵山一日行程。规划、调整行程时调用，修改时沿用未变的条件。只读，不下单。")
    public String planDay(@P("今天、明天、后天或 yyyy-MM-dd") String date,
            @P("入园 HH:mm，默认09:00") String start, @P("最晚离园 HH:mm，默认16:00") String end,
            @P("逗号分隔的目标：灵山大佛、灵山梵宫、九龙灌浴、吉祥愿、五印坛城、祥符禅寺、五智门、天下第一掌。指定场次写成 九龙灌浴@10:00") String places,
            @P("总人数，默认1") int people, @P("老人同行或少走路") boolean slow,
            @P("雨天方案") boolean rain, @P("安排素食午餐") boolean lunch) {
        try {
            Plan plan = solve(new Request(date, start, end, Arrays.asList(places.split("[,，、]")), people, slow, rain, lunch));
            String text = plan.request() + "；行程 " + plan.visits() + "；预计 " + plan.exit()
                    + " 离园；提醒 " + plan.warnings() + "。未下单。";
            return ToolCards.withCard(text, "trip_plan", Map.of("plan", plan));
        } catch (IllegalArgumentException e) {
            return "请调整规划条件：" + e.getMessage();
        }
    }

    private static int minute(String value) {
        try {
            if (value == null || !value.matches("[0-9]{2}:[0-9]{2}")) throw new IllegalArgumentException("时间请使用 HH:mm");
            return LocalTime.parse(value).toSecondOfDay()/60;
        } catch (DateTimeParseException e) { throw new IllegalArgumentException("请检查时分"); }
    }
    private static String time(int value) { return LocalTime.of(value/60,value%60).toString(); }

    public Plan solve(Request req) {
        if (req == null || req.date()==null || req.stops()==null || req.stops().size()>7
                || req.people()<1 || req.people()>20) throw new IllegalArgumentException("最多选 7 站，人数为 1 至 20");
        LocalDate today = LocalDate.now(ZONE);
        LocalDate date = switch(req.date()) {
            case "今天" -> today;
            case "明天" -> today.plusDays(1);
            case "后天" -> today.plusDays(2);
            default -> TicketBookingTools.parseDate(req.date());
        };
        if (date.isBefore(today)) throw new IllegalArgumentException("请选择今天或以后的日期");
        int start=minute(req.start()), end=minute(req.end());
        if (start<450 || start>990 || end>1050 || end<=start)
            throw new IllegalArgumentException("入园需在 07:30 至 16:30，离园须晚于入园且不晚于 17:30");
        List<String> warnings = new ArrayList<>();
        if (date.equals(today) && LocalTime.now(ZONE).toSecondOfDay()/60 > start)
            warnings.add("入园时间已过，当前为模拟行程，请调整时间再出发");
        Set<String> names = new LinkedHashSet<>();
        List<Task> tasks = new ArrayList<>();
        for (String raw : req.stops()) {
            if (raw==null || raw.length()>40) throw new IllegalArgumentException("请检查景点名称");
            String stop=raw.trim().replace("《","").replace("》","");
            if ("梵宫".equals(stop)) stop="灵山梵宫";
            if ("大佛".equals(stop)) stop="灵山大佛";
            if ("灵山佛掌".equals(stop)) stop="天下第一掌";
            if (stop.isEmpty() || !names.add(stop)) continue;
            String[] parts=stop.split("@",-1);
            String name=parts[0];
            boolean show=name.equals("九龙灌浴") || name.equals("吉祥愿");
            if (parts.length>2 || !show && parts.length>1) throw new IllegalArgumentException("仅演出可指定场次");
            String location=name.equals("吉祥愿") ? "灵山梵宫" : name;
            int node=ParkGraph.index(location);
            if (node<1 || node>7) throw new IllegalArgumentException("暂不支持该景点："+name);
            int open=450, close=1050;
            for (var venue : schedule.venues()) {
                if (location.equals(venue.getName()) || node==3 && "梵宫".equals(venue.getName())) {
                    open=minute(venue.getOpen()); close=minute(venue.getClose());
                }
            }
            if (show) {
                int fixed=parts.length==2 ? minute(parts[1]) : -1;
                var slots=schedule.openTimesOf(name,date).stream().map(t->t.toSecondOfDay()/60)
                        .filter(t->fixed<0 || t==fixed).sorted().toList();
                if (slots.isEmpty()) { warnings.add(stop+" 当日无可用场次"); continue; }
                tasks.add(new Task(stop,node,node==2?20:30,open,close,slots,10,
                        node==2?"提前 10 分钟到场 · 露天":"梵宫圣坛 · 提前 10 分钟入场"));
            } else {
                int duration=switch(node){case 3,7 -> 40; case 4,6 -> 25; default -> 10;};
                tasks.add(new Task(stop,node,duration,open,close,List.of(),0,
                        node==7?"有台阶，量力而行":node==3?"室内参观":"自由参观"));
            }
        }
        if (req.rain()) warnings.add("雨天预留额外步行时间，露天演出以现场公告为准");
        if (req.lunch()) {
            List<Integer> seats;
            try {
                String restaurant=dining.listRestaurants().stream()
                        .filter(r->"灵山素食馆".equals(r.name())).findFirst().orElseThrow().id();
                seats=dining.listSlots(restaurant,date).stream().filter(s->s.remaining()>=req.people())
                        .map(s->minute(s.time())).filter(t->t>=660 && t<=810).sorted().toList();
            } catch (RuntimeException ex) {
                seats=List.of();
                warnings.add("餐位查询暂不可用，可稍后单独查询");
            }
            if (!seats.isEmpty()) tasks.add(new Task("灵山素食馆",8,45,660,840,seats,0,"查询时有位，尚未预订"));
            else if (warnings.stream().noneMatch(s->s.startsWith("餐位"))) warnings.add("暂无适合人数的午餐时段");
        }
        if (names.isEmpty() && !req.lunch()) throw new IllegalArgumentException("请至少选择一个景点或演出");
        Request normalized=new Request(date.toString(), req.start(),req.end(),List.copyOf(names),
                req.people(),req.slow(),req.rain(),req.lunch());
        Search search=new Search(tasks,normalized,end);
        search.visit(0,0,start,0,0);
        for (int i=0;i<tasks.size();i++) if ((search.mask & (1<<i))==0)
            warnings.add(tasks.get(i).name()+" 未排入，时间冲突或无法按时返回，请调整场次或延长停留");
        return new Plan(normalized,search.best,search.walk,time(search.finish),warnings);
    }

    // 最多八项。对每个顺序只尝试最早可行场次，留出进场和返程时间。
    private static final class Search {
        final List<Task> tasks;
        final Request req;
        final int deadline;
        final List<Visit> path = new ArrayList<>();
        List<Visit> best=List.of();
        int mask,walk,finish,score=Integer.MIN_VALUE;
        Search(List<Task> tasks,Request req,int deadline){this.tasks=tasks;this.req=req;this.deadline=deadline;}
        int minutes(int a,int b) {
            return (int)Math.ceil(ParkGraph.minutes(a,b)*(req.slow()?1.3:1)*(req.rain()?1.2:1));
        }
        void visit(int used,int node,int now,int walked,int priority) {
            int back=minutes(node,0);
            if (now+back>deadline) return;
            int value=priority-(walked+back)*(req.slow()?10:2)-now-back;
            if (value>score) {
                score=value; best=List.copyOf(path); mask=used; walk=walked+back; finish=now+back;
            }
            for (int i=0;i<tasks.size();i++) {
                if ((used & (1<<i))!=0) continue;
                Task task=tasks.get(i);
                int leg=minutes(node,task.node());
                int begin=Math.max(now+leg,task.open())+task.buffer();
                if (!task.slots().isEmpty()) {
                    int slot=-1;
                    for (int t : task.slots()) if (t>=begin) { slot=t; break; }
                    if (slot<0) continue;
                    begin=slot;
                }
                int leave=begin+task.duration();
                if (leave>task.close() || leave+minutes(task.node(),0)>deadline) continue;
                int weight=100000+(task.slots().isEmpty()?0:5000)+(task.name().contains("@")?5000:0);
                if(req.rain() && task.node()==3) weight+=1500;
                path.add(new Visit(task.name(),time(begin),time(leave),leg,task.note()));
                visit(used | (1<<i),task.node(),leave,walked+leg,priority+weight);
                path.remove(path.size()-1);
            }
        }
    }
}
