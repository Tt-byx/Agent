package com.scenic.ai.spot;

import com.scenic.ai.integration.mock.MockNavigationGateway;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ParkGraphTest {
    @Test void allRoutesAreConnectedSymmetricAndInsideIllustration() {
        for (int i=0;i<ParkGraph.NODES.size();i++) {
            for (int j=0;j<ParkGraph.NODES.size();j++) {
                var route=ParkGraph.route(i,j);
                assertEquals(route.walkMinutes(),ParkGraph.minutes(j,i));
                if (i!=j) assertTrue(route.walkMinutes()>0);
                var points=route.points();
                assertEquals(ParkGraph.NODES.get(i).point(),points.get(0));
                assertEquals(ParkGraph.NODES.get(j).point(),points.get(points.size()-1));
                for (var p:points) {
                    assertTrue(p.x()>=0 && p.x()<941 && p.y()>=0 && p.y()<1672);
                }
            }
        }
    }

    @Test void agentUsesParkPathsAndPerformanceVenues() {
        var gateway=new MockNavigationGateway();
        assertEquals(12,gateway.route("九龙灌浴","梵宫").walkMinutes());
        assertEquals("灵山梵宫",gateway.route("入口","《吉祥愿》@14:30").to());
        assertTrue(gateway.route("五印坛城","灵山梵宫").points().stream().anyMatch(p->p.name().equals("坛城桥西")));
        assertEquals("卫生间·九龙灌浴东侧",gateway.nearest("卫生间","九龙灌浴").to());
        assertThrows(IllegalArgumentException.class,()->gateway.route("未知","大佛"));
    }
}
