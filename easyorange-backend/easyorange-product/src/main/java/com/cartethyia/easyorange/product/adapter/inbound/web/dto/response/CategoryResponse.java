package com.cartethyia.easyorange.product.adapter.inbound.web.dto.response;

/**
 * C 端分类响应 — 只暴露公开展示字段。
 * <p>
 * 不返回 {@code status}：读路径只查启用分类，这个字段恒为「启用」；也不返回 {@code createTime}：
 * 前端从未使用。树结构只在 admin 的 {@code /tree} 用，这里恒定平铺一层，故没有 {@code children}。
 */
public record CategoryResponse(
        String id,
        String name,
        /** 一级分类为 null。 */
        String parentId,
        Integer level,
        String icon,
        Integer sortOrder,
        Integer productCount) {}
