package com.cartethyia.easyorange.product.adapter.inbound.web.assembler;

import com.cartethyia.easyorange.product.adapter.inbound.web.dto.response.CategoryResponse;
import com.cartethyia.easyorange.product.application.query.readmodel.CategoryReadModel;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class CategoryAssembler {

    public List<CategoryResponse> toCategoryResponses(List<CategoryReadModel> readModels) {
        if (readModels == null || readModels.isEmpty()) {
            return List.of();
        }

        return readModels.stream().map(this::toCategoryResponse).toList();
    }

    private CategoryResponse toCategoryResponse(CategoryReadModel model) {
        return new CategoryResponse(
                model.id(),
                model.name(),
                model.parentId(),
                model.level(),
                model.icon(),
                model.sortOrder(),
                model.productCount());
    }
}
