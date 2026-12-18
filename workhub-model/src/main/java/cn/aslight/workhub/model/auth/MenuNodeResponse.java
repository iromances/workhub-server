package cn.aslight.workhub.model.auth;

import java.util.List;

/**
 * 侧边栏菜单节点：key 取权限编码，path 是菜单路由；目录没有路由，path 为空。
 */
public record MenuNodeResponse(String key,
                               String label,
                               String path,
                               List<MenuNodeResponse> children) {
}
