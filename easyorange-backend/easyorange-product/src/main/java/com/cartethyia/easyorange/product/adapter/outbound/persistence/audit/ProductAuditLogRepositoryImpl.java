package com.cartethyia.easyorange.product.adapter.outbound.persistence.audit;

import com.cartethyia.easyorange.common.idgen.IdGenerator;
import com.cartethyia.easyorange.product.domain.entity.ProductAuditLog;
import com.cartethyia.easyorange.product.domain.repository.ProductAuditLogRepository;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Primary
@Repository
@RequiredArgsConstructor
public class ProductAuditLogRepositoryImpl implements ProductAuditLogRepository {

    private final ProductAuditLogMapper productAuditLogMapper;
    private final ProductAuditLogConverter dataMapper;
    private final IdGenerator idGenerator;

    @Override
    public void save(ProductAuditLog auditLog) {
        var dataObject = dataMapper.toDataObject(auditLog);
        dataObject.setId(idGenerator.generateId());
        productAuditLogMapper.insert(dataObject);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProductAuditLog> findByProductId(String productId) {
        return productAuditLogMapper.selectByProductId(productId).stream()
                .map(dataMapper::toDomainEntity)
                .toList();
    }
}
