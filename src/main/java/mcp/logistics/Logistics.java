package mcp.logistics;

import arc.math.geom.Point2;
import mindustry.gen.Building;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.MassDriver;
import mindustry.world.blocks.distribution.Sorter;
import mindustry.world.blocks.storage.Unloader;

import java.util.Map;

import static mcp.core.JsonText.quote;

/** 图例与物流说明共用方块名。只把实际有固定朝向的带子画成箭头。 */
public final class Logistics {
    private Logistics() {}

    public record Part(char symbol, String rule) {}

    private static final Map<String, Part> parts = Map.ofEntries(
        Map.entry("conveyor", new Part('>', "向前输送，可接收侧面来料。")),
        Map.entry("titanium-conveyor", new Part('>', "高速带，仍需隔离侧面来料。")),
        Map.entry("armored-conveyor", new Part('>', "可阻隔工厂侧向出料，侧面指入的传送带仍可供料。")),
        Map.entry("plastanium-conveyor", new Part('>', "成组运输，检查装载与卸载端的吞吐。")),
        Map.entry("router", new Part('R', "向可接收的相邻格轮流分配，连续串接可能回流。")),
        Map.entry("distributor", new Part('A', "大范围分配，检查整个外围是否有误接。")),
        Map.entry("junction", new Part('+', "两轴独立直通，不能转弯。")),
        Map.entry("overflow-gate", new Part('O', "直行优先，直行受阻才供两侧。")),
        Map.entry("underflow-gate", new Part('U', "两侧优先，两侧都无法接收才直行。")),
        Map.entry("sorter", new Part('S', "指定物品直行，其他物品向两侧输出。")),
        Map.entry("inverted-sorter", new Part('I', "指定物品向两侧输出，其他物品直行。")),
        Map.entry("bridge-conveyor", new Part('H', "跨越建筑或地形，按桥端链接判断去向。")),
        Map.entry("phase-conveyor", new Part('H', "远距离桥接，需供电。")),
        Map.entry("mass-driver", new Part('M', "成批发射到目标质量驱动器，需供电。")),
        Map.entry("unloader", new Part('L', "从相邻建筑抽取物品，检查筛选配置与出料方向。"))
    );

    public static Part part(String name) {
        return parts.get(name);
    }

    public static void appendConfig(StringBuilder json, Building b) {
        if (b instanceof Sorter.SorterBuild sorter) {
            json.append(",\"config_item\":").append(quote(sorter.sortItem == null ? null : sorter.sortItem.name));
        } else if (b instanceof Unloader.UnloaderBuild unloader) {
            json.append(",\"config_item\":").append(quote(unloader.sortItem == null ? null : unloader.sortItem.name));
        } else if (b instanceof ItemBridge.ItemBridgeBuild bridge) {
            json.append(",\"bridge_to\":").append(link(bridge.link));
        } else if (b instanceof MassDriver.MassDriverBuild driver) {
            json.append(",\"link_to\":").append(link(driver.link));
        }
    }

    private static String link(int pos) {
        return pos == -1 ? "null" : "[" + Point2.x(pos) + "," + Point2.y(pos) + "]";
    }
}
