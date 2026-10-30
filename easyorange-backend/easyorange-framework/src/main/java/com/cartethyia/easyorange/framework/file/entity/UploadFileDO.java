package com.cartethyia.easyorange.framework.file.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.cartethyia.easyorange.common.entity.BaseDO;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

@Getter
@Setter
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
@TableName("eo_upload_file")
public class UploadFileDO extends BaseDO {

    private String fileName;

    private String filePath;

    private String fileUrl;

    private Long fileSize;

    private String fileType;

    private String mimeType;

    private String md5;

    private String storageType;

    private String storageKey;

    private String businessType;

    private String businessId;

    private String uploaderId;

    private Integer status;
}
