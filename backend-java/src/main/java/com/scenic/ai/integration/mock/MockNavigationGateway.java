package com.scenic.ai.integration.mock;

import com.scenic.ai.integration.NavigationGateway;
import com.scenic.ai.spot.ParkGraph;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

@Component
@ConditionalOnProperty(prefix="demo.gateway", name="mode", havingValue="mock", matchIfMissing=true)
public class MockNavigationGateway implements NavigationGateway {
    @Override
    public List<Facility> facilities(String type) {
        return IntStream.range(0,ParkGraph.NODES.size()).filter(i -> {
            String kind=ParkGraph.NODES.get(i).kind();
            return !kind.equals("景点") && !kind.equals("路口") && (type==null || type.isBlank() || type.contains(kind) || kind.contains(type));
        }).mapToObj(i -> {
            var n=ParkGraph.NODES.get(i);
            String area=n.name().substring(n.name().lastIndexOf('·')+1);
            return new Facility("park-"+i,n.name(),n.kind(),area,n.x(),n.y(),"示意位置，以现场标识为准");
        }).toList();
    }

    private int resolve(String name) {
        int id=ParkGraph.index(name);
        if (id<0) throw new IllegalArgumentException("未在园内路网找到该地点，请指定景点或游客中心");
        return id;
    }

    @Override
    public Route route(String fromName, String toName) {
        return ParkGraph.route(resolve(fromName),resolve(toName));
    }

    @Override
    public Route nearest(String type, String fromName) {
        int from=resolve(fromName);
        int to=facilities(type).stream().map(f->ParkGraph.index(f.name()))
                .min(Comparator.comparingInt(id->ParkGraph.minutes(from,id)))
                .orElseThrow(()->new IllegalArgumentException("暂无该类园内设施"));
        return ParkGraph.route(from,to);
    }
}
