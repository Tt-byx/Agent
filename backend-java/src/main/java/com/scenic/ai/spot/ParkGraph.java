package com.scenic.ai.spot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ai.integration.NavigationGateway.Point;
import com.scenic.ai.integration.NavigationGateway.Route;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.*;

/** 插画坐标与步行估时的唯一数据源，同时由前端打包。节点下标是稳定 ID。 */
public final class ParkGraph {
    public record Node(String name, int x, int y, String kind, List<String> aliases, List<Integer> label) {
        public Point point() { return new Point(name, x, y); }
    }
    private record Edge(int from, int to, int minutes, List<List<Integer>> via) {}
    private record Graph(int width, int height, List<Node> nodes, List<Edge> edges) {}
    private static final Graph GRAPH = load();
    public static final List<Node> NODES = List.copyOf(GRAPH.nodes());
    private static final int[][] TIME = new int[NODES.size()][NODES.size()];
    private static final int[][] NEXT = new int[NODES.size()][NODES.size()];
    private static final Map<List<Integer>, List<Point>> BENDS = new HashMap<>();

    private ParkGraph() {}

    private static Graph load() {
        try (var input = new ClassPathResource("park-map.json").getInputStream()) {
            return new ObjectMapper().readValue(input, Graph.class);
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取园区路网", ex);
        }
    }

    static {
        int n = NODES.size();
        for (int i=0;i<n;i++) {
            Arrays.fill(TIME[i], 100000);
            Arrays.fill(NEXT[i], -1);
            TIME[i][i]=0;
        }
        for (Edge e : GRAPH.edges()) {
            int a=e.from(), b=e.to();
            TIME[a][b]=TIME[b][a]=e.minutes();
            NEXT[a][b]=b;
            NEXT[b][a]=a;
            List<Point> via=e.via().stream().map(xy->new Point("步道", xy.get(0), xy.get(1))).toList();
            BENDS.put(List.of(a,b),via);
            List<Point> reverse=new ArrayList<>(via);
            Collections.reverse(reverse);
            BENDS.put(List.of(b,a),reverse);
        }
        for (int k=0;k<n;k++) for (int i=0;i<n;i++) for (int j=0;j<n;j++) {
            if (TIME[i][k]+TIME[k][j]<TIME[i][j]) {
                TIME[i][j]=TIME[i][k]+TIME[k][j];
                NEXT[i][j]=NEXT[i][k];
            }
        }
        for (int i=1;i<n;i++) if (NEXT[0][i]<0) throw new IllegalStateException("孤立的地图节点 "+i);
    }

    public static int minutes(int from, int to) { return TIME[from][to]; }

    public static int index(String name) {
        if (name==null || name.isBlank()) return -1;
        String key=name.trim().split("@",2)[0].replace("《","").replace("》","");
        for (int i=0;i<NODES.size();i++) {
            Node n=NODES.get(i);
            if (key.equals(n.name()) || n.aliases()!=null && n.aliases().contains(key)) return i;
        }
        return -1;
    }

    public static Route route(int from, int to) {
        List<Point> line = new ArrayList<>();
        List<String> steps = new ArrayList<>();
        line.add(NODES.get(from).point());
        for (int i=from;i!=to;) {
            int j=NEXT[i][to];
            line.addAll(BENDS.get(List.of(i,j)));
            line.add(NODES.get(j).point());
            steps.add(NODES.get(i).name()+" → "+NODES.get(j).name()+"，约 "+minutes(i,j)+" 分钟");
            i=j;
        }
        int duration=minutes(from,to);
        // 兼容原导航工具的距离字段。按 75 米/分钟粗估，不使用插画像素计算距离。
        return new Route(NODES.get(from).name(),NODES.get(to).name(),duration*75,duration,line,steps);
    }
}
