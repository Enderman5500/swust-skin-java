package cn.edu.swust.mc.skin.plugins.mcserverpanel;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** 域名/IP 格式校验与 DNS 解析检查。 */
final class DomainChecker {
    private static final Pattern HOST = Pattern.compile(
            "^(?=.{1,253}$)(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)*[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$");
    private static final Pattern IPV6 = Pattern.compile("^[0-9A-Fa-f:.]{2,64}$");

    Map<String, Object> check(String raw) {
        String domain = raw == null ? "" : raw.trim();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("domain", domain);
        if (domain.isEmpty()) {
            result.put("ok", false);
            result.put("message", "未填写域名或 IP");
            result.put("addresses", List.of());
            return result;
        }
        if (!HOST.matcher(domain).matches() && !IPV6.matcher(domain).matches()) {
            result.put("ok", false);
            result.put("message", "域名格式不正确");
            result.put("addresses", List.of());
            return result;
        }
        FutureTask<List<String>> task = new FutureTask<>(() -> {
            InetAddress[] addresses = InetAddress.getAllByName(domain);
            List<String> values = new ArrayList<>();
            for (InetAddress address : addresses) values.add(address.getHostAddress());
            return values;
        });
        Thread.ofVirtual().name("mc-domain-check").start(task);
        try {
            List<String> addresses = task.get(5, TimeUnit.SECONDS);
            result.put("addresses", addresses);
            result.put("ok", !addresses.isEmpty());
            result.put("message", addresses.isEmpty()
                    ? "没有解析到地址"
                    : "解析正常，返回 " + addresses.size() + " 个地址");
        } catch (Exception e) {
            task.cancel(true);
            result.put("addresses", List.of());
            result.put("ok", false);
            result.put("message", "解析失败：无法在 5 秒内获得 DNS 结果");
        }
        return result;
    }
}
