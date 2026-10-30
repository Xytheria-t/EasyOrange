package com.cartethyia.easyorange.ai.adapter.inbound.web.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * 拍照识别请求 — 图片必填，卖家备注可选。
 * <p>
 * 备注补的是照片看不出来的信息（型号 / 购买年份 / 维修史 / 配件 / 心理价）：没有它，成色与所在地只能靠猜，
 * 视觉识别失败时整单也无法降级。上限 500 字与决策首轮上下文的成本对齐。
 */
public record AutoListingRequest(
        @NotEmpty(message = "请至少上传一张图片") @Size(max = 9, message = "图片数量不能超过 9 张")
        List<@NotBlank(message = "图片地址不能为空") String> imageUrls,

        @Size(max = 500, message = "卖家备注不能超过 500 个字符") String sellerNote) {

    public AutoListingRequest {
        sellerNote = sellerNote == null || sellerNote.isBlank() ? null : sellerNote.trim();
    }
}
