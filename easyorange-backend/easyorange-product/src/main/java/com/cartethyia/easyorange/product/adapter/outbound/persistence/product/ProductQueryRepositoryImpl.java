package com.cartethyia.easyorange.product.adapter.outbound.persistence.product;

import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.cartethyia.easyorange.common.result.PageResult;
import com.cartethyia.easyorange.product.adapter.outbound.cache.ProductCacheConstant;
import com.cartethyia.easyorange.product.adapter.outbound.persistence.category.CategoryDO;
import com.cartethyia.easyorange.product.adapter.outbound.persistence.category.CategoryMapper;
import com.cartethyia.easyorange.product.adapter.outbound.persistence.search.HotKeywordBufferAdapter;
import com.cartethyia.easyorange.product.adapter.outbound.persistence.search.HotKeywordDO;
import com.cartethyia.easyorange.product.adapter.outbound.persistence.search.HotKeywordMapper;
import com.cartethyia.easyorange.product.adapter.outbound.persistence.search.SearchHistoryDO;
import com.cartethyia.easyorange.product.adapter.outbound.persistence.search.SearchHistoryMapper;
import com.cartethyia.easyorange.product.application.port.query.ProductQueryRepository;
import com.cartethyia.easyorange.product.application.query.ProductSearchCriteria;
import com.cartethyia.easyorange.product.application.query.readmodel.HotKeywordReadModel;
import com.cartethyia.easyorange.product.application.query.readmodel.ProductReadModel;
import com.cartethyia.easyorange.product.application.query.readmodel.SearchHistoryReadModel;
import com.cartethyia.easyorange.product.application.query.readmodel.SellerReadModel;
import com.cartethyia.easyorange.product.application.service.SearchHistoryBufferAppService;
import com.cartethyia.easyorange.product.domain.constant.ProductConstant;
import com.cartethyia.easyorange.product.domain.enums.ConditionLevel;
import com.cartethyia.easyorange.product.domain.enums.ProductStatus;
import com.cartethyia.easyorange.product.domain.repository.CategoryRepository;
import com.cartethyia.easyorange.product.domain.valueobject.CategoryId;
import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Repository
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class ProductQueryRepositoryImpl implements ProductQueryRepository {

    private final ProductMapper productMapper;
    private final ProductDetailMapper productDetailMapper;
    private final ProductImageMapper productImageMapper;
    private final CategoryMapper categoryMapper;
    private final SearchHistoryMapper searchHistoryMapper;
    private final HotKeywordMapper hotKeywordMapper;
    private final HotKeywordBufferAdapter hotKeywordBuffer;
    private final RedisTemplate<Object, Object> redisTemplate;
    private final SearchHistoryBufferAppService searchHistoryBufferService;
    private final CategoryRepository categoryRepository;

    // ── 商品查询 ──

    @Override
    @Transactional(readOnly = true)
    public PageResult<ProductReadModel> searchProducts(ProductSearchCriteria criteria) {
        var page = new Page<ProductDO>(criteria.effectivePageNum(), criteria.effectivePageSize());

        String keyword = criteria.keyword();
        String categoryId = criteria.categoryId();
        String status = criteria.status();
        BigDecimal minPrice = criteria.minPrice();
        BigDecimal maxPrice = criteria.maxPrice();
        String conditionLevel = criteria.conditionLevel();
        String sort = criteria.sort();
        Boolean hasDiscount = criteria.hasDiscount();

        if (keyword != null && !keyword.isBlank()) {
            var searchCriteria = new ProductMapper.ProductSearchCriteria(
                    keyword,
                    status != null ? ProductStatus.fromCode(status) : ProductStatus.ONLINE,
                    minPrice,
                    maxPrice,
                    conditionLevel != null ? ConditionLevel.fromCode(conditionLevel) : null,
                    hasDiscount);
            return convertToReadModelPage(productMapper.searchByFullText(page, searchCriteria));
        }

        var wrapper = ChainWrappers.lambdaQueryChain(productMapper);
        if (categoryId != null) {
            // 类目子树为空 = 传了不存在的类目 ID（或该类目已下架）：直接返回空页。
            // 继续往下走会拼出 `category_id IN ()` —— MySQL 拒绝空 IN 列表，整条请求变 500
            var categoryIds = resolveCategoryIdsWithChildren(categoryId);
            if (categoryIds.isEmpty()) {
                return PageResult.of(List.of(), 0L, criteria.effectivePageNum(), criteria.effectivePageSize());
            }
            wrapper.in(ProductDO::getCategoryId, categoryIds);
        }
        wrapper.eq(ProductDO::getStatus, Objects.requireNonNullElse(status, ProductStatus.ONLINE.getCode()));
        if (minPrice != null) wrapper.ge(ProductDO::getPrice, minPrice);
        if (maxPrice != null) wrapper.le(ProductDO::getPrice, maxPrice);
        if (conditionLevel != null) wrapper.eq(ProductDO::getConditionLevel, conditionLevel);
        if (Boolean.TRUE.equals(hasDiscount)) {
            wrapper.apply("original_price IS NOT NULL AND original_price > price");
        }
        applySort(wrapper, sort);

        return convertToReadModelPage(wrapper.page(page));
    }

    @Override
    @Transactional(readOnly = true)
    public PageResult<ProductReadModel> findProductsBySellerId(
            String sellerId, String status, Integer pageNum, Integer pageSize) {
        var wrapper = ChainWrappers.lambdaQueryChain(productMapper);
        wrapper.eq(ProductDO::getUserId, sellerId);
        if (status != null) wrapper.eq(ProductDO::getStatus, status);
        wrapper.orderByDesc(ProductDO::getCreateTime);
        return convertToReadModelPage(wrapper.page(new Page<>(pageNum, pageSize)));
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProductReadModel> findProductsByIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return ChainWrappers.lambdaQueryChain(productMapper).in(ProductDO::getId, ids).list().stream()
                .map(this::convertToReadModel)
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public ProductReadModel findProductById(String id) {
        var product = productMapper.selectById(id);
        return product != null ? convertToReadModel(product) : null;
    }

    // ── 关联数据查询 ──

    @Override
    @Transactional(readOnly = true)
    public List<CategoryInfo> findCategoriesByIds(List<String> categoryIds) {
        if (categoryIds == null || categoryIds.isEmpty()) return List.of();
        return ChainWrappers.lambdaQueryChain(categoryMapper).in(CategoryDO::getId, categoryIds).list().stream()
                .map(c -> new CategoryInfo(c.getId(), c.getName(), c.getParentId(), c.getLevel(), c.getSortOrder()))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProductDetailInfo> findDetailsByProductIds(List<String> productIds) {
        if (productIds == null || productIds.isEmpty()) return List.of();
        return productDetailMapper.selectDetailsByProductIds(productIds).stream()
                .map(d -> new ProductDetailInfo(d.getProductId(), d.getDescription()))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProductImageInfo> findImagesByProductIds(List<String> productIds) {
        if (productIds == null || productIds.isEmpty()) return List.of();
        return ChainWrappers.lambdaQueryChain(productImageMapper)
                .in(ProductImageDO::getProductId, productIds)
                .orderByAsc(ProductImageDO::getSortOrder)
                .list()
                .stream()
                .map(img -> new ProductImageInfo(
                        img.getProductId(), img.getImageUrl(), img.getSortOrder(), Objects.equals(img.getIsMain(), 1)))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<SellerReadModel> findSellersByIds(Set<String> sellerIds) {
        if (sellerIds == null || sellerIds.isEmpty()) return List.of();
        return productMapper.selectSellersByIds(sellerIds);
    }

    // ── 搜索历史与热词 ──

    @Override
    @Transactional(readOnly = true)
    public List<SearchHistoryReadModel> findSearchHistoryByUserId(String userId, Integer limit) {
        int lim = limit != null ? limit : ProductCacheConstant.SEARCH_HISTORY_MAX_SIZE;
        String key = ProductCacheConstant.SEARCH_HISTORY_KEY_PREFIX + userId;
        List<Object> history = redisTemplate.opsForList().range(key, 0, lim - 1);

        if (history != null && !history.isEmpty()) {
            return history.stream()
                    .map(Object::toString)
                    .distinct()
                    .limit(lim)
                    .map(k -> new SearchHistoryReadModel(null, k, null))
                    .toList();
        }

        return ChainWrappers.lambdaQueryChain(searchHistoryMapper)
                .eq(SearchHistoryDO::getUserId, userId)
                .orderByDesc(SearchHistoryDO::getSearchTime)
                .page(new Page<>(1, lim, false))
                .getRecords()
                .stream()
                .map(h -> new SearchHistoryReadModel(h.getId(), h.getKeyword(), h.getSearchTime()))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<HotKeywordReadModel> findHotKeywords(Integer limit) {
        int lim = limit != null ? limit : 10;
        Set<Object> topKeywords =
                redisTemplate.opsForZSet().reverseRange(ProductCacheConstant.HOT_KEYWORD_ZSET_KEY, 0, lim - 1);

        if (topKeywords != null && !topKeywords.isEmpty()) {
            return topKeywords.stream()
                    .map(k -> {
                        int count = Optional.ofNullable(
                                        redisTemplate.opsForZSet().score(ProductCacheConstant.HOT_KEYWORD_ZSET_KEY, k))
                                .map(Number::intValue)
                                .orElse(0);
                        return new HotKeywordReadModel(null, k.toString(), count, calculateHotLevel(count));
                    })
                    .toList();
        }

        return ChainWrappers.lambdaQueryChain(hotKeywordMapper)
                .orderByDesc(HotKeywordDO::getSearchCount)
                .page(new Page<>(1, lim, false))
                .getRecords()
                .stream()
                .map(k -> new HotKeywordReadModel(
                        k.getId(), k.getKeyword(), k.getSearchCount(), calculateHotLevel(k.getSearchCount())))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<String> findSearchSuggestions(String keyword, Integer limit) {
        if (keyword == null || keyword.isBlank()) return List.of();

        int lim = limit != null ? limit : 10;
        Set<Object> allKeywords =
                redisTemplate.opsForZSet().reverseRange(ProductCacheConstant.HOT_KEYWORD_ZSET_KEY, 0, -1);

        if (allKeywords != null && !allKeywords.isEmpty()) {
            String lowerKeyword = keyword.toLowerCase();
            return allKeywords.stream()
                    .map(Object::toString)
                    .filter(k -> k.toLowerCase().contains(lowerKeyword))
                    .limit(lim)
                    .toList();
        }

        return ChainWrappers.lambdaQueryChain(hotKeywordMapper)
                .like(HotKeywordDO::getKeyword, keyword)
                .orderByDesc(HotKeywordDO::getSearchCount)
                .page(new Page<>(1, lim, false))
                .getRecords()
                .stream()
                .map(HotKeywordDO::getKeyword)
                .toList();
    }

    // ── 搜索历史写入 ──

    @Override
    public void saveSearchHistory(String userId, String keyword) {
        if (keyword == null || keyword.isBlank()) return;

        String key = ProductCacheConstant.searchHistoryKey(userId);
        redisTemplate.opsForList().remove(key, 0, keyword);
        redisTemplate.opsForList().leftPush(key, keyword);
        redisTemplate.opsForList().trim(key, 0, ProductCacheConstant.SEARCH_HISTORY_MAX_SIZE - 1);

        // 热词是非关键路径的旁挂增强：Redis / DB 抖了只丢这一次计数，
        // 绝不能连带让上面的搜索历史记录失败（record 内部已兜，这里是写路径这一层的兜底）。
        try {
            hotKeywordBuffer.record(keyword);
        } catch (Exception e) {
            log.warn("action=recordHotKeywordFailed keyword={}", keyword, e);
        }

        searchHistoryBufferService.addToBuffer(userId, keyword);
    }

    // ── 以下两个是真删库，必须覆盖类级 readOnly：
    // MySQL 下 readOnly 事务执行 DELETE 抛「Cannot execute statement in a READ ONLY transaction」

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void clearSearchHistory(String userId) {
        redisTemplate.delete(ProductCacheConstant.searchHistoryKey(userId));
        ChainWrappers.lambdaUpdateChain(searchHistoryMapper)
                .eq(SearchHistoryDO::getUserId, userId)
                .remove();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteSearchHistoryById(String historyId, String userId) {
        ChainWrappers.lambdaUpdateChain(searchHistoryMapper)
                .eq(SearchHistoryDO::getId, historyId)
                .eq(SearchHistoryDO::getUserId, userId)
                .remove();
    }

    // ── 统计 ──

    @Override
    @Transactional(readOnly = true)
    public long countByStatus(String status) {
        // null = 不过滤状态（仪表盘总商品数）；直接 eq(null) 会拼出 status = NULL 恒假
        return ChainWrappers.lambdaQueryChain(productMapper)
                .eq(status != null, ProductDO::getStatus, status)
                .count();
    }

    // ── 私有辅助方法 ──

    private PageResult<ProductReadModel> convertToReadModelPage(Page<ProductDO> productPage) {
        var records =
                productPage.getRecords().stream().map(this::convertToReadModel).toList();
        return PageResult.of(
                records, productPage.getTotal(), (int) productPage.getCurrent(), (int) productPage.getSize());
    }

    /**
     * 只填 {@code eo_product} 单表能拿到的列：description / categoryName / username 要 join 副表或用户表，
     * 留给消费方按需补（列表由 {@code ProductQueryHandler} 批量补、AI 详情适配器单件补）—— 放进这里会让
     * {@code findProductsByIds} 的批量路径退化成 N+1。
     * <p>
     * location 是原始列值、不在这里脱敏：脱敏属展示边界的职责，由买家可见的出口（商品详情 VO、AI 详情适配器）
     * 各自处理。
     */
    private ProductReadModel convertToReadModel(ProductDO product) {
        return ProductReadModel.builder()
                .id(product.getId())
                .sellerId(product.getUserId())
                .categoryId(product.getCategoryId())
                .title(product.getName())
                .price(product.getPrice())
                .originalPrice(product.getOriginalPrice())
                .stock(product.getStock())
                .status(product.getStatus().getCode())
                .statusDesc(product.getStatus().getDesc())
                .views(product.getViewCount())
                .condition(
                        product.getConditionLevel() != null
                                ? product.getConditionLevel().getCode()
                                : null)
                .conditionDesc(
                        product.getConditionLevel() != null
                                ? product.getConditionLevel().getDesc()
                                : null)
                .location(product.getLocation())
                .images(List.of())
                .mainImageUrl("")
                .createTime(product.getCreateTime())
                .updateTime(product.getUpdateTime())
                .build();
    }

    private void applySort(LambdaQueryChainWrapper<ProductDO> wrapper, String sort) {
        if (sort == null || sort.isBlank() || "default".equals(sort)) {
            wrapper.orderByDesc(ProductDO::getCreateTime);
            return;
        }
        switch (sort) {
            case "price_asc" -> wrapper.orderByAsc(ProductDO::getPrice);
            case "price_desc" -> wrapper.orderByDesc(ProductDO::getPrice);
            case "view", "popular" -> wrapper.orderByDesc(ProductDO::getViewCount);
            default -> wrapper.orderByDesc(ProductDO::getCreateTime);
        }
    }

    /**
     * 展开分类子树为 id 列表 — 按分类筛选商品时，一级分类应包含其下所有叶子分类的商品。
     * <p>
     * 用仓储的递归 CTE（{@code selectSubtreeIds}）而非「自身 + 直接子级」：
     * 后者在 3 级树上会漏掉孙子分类的商品（与商品计数的旧 bug 同一个根因）。
     */
    private List<String> resolveCategoryIdsWithChildren(String categoryId) {
        return categoryRepository.findSubtreeIds(CategoryId.of(categoryId)).stream()
                .map(CategoryId::value)
                .toList();
    }

    private static Integer calculateHotLevel(int searchCount) {
        if (searchCount >= ProductConstant.HOT_LEVEL_5_THRESHOLD) return 5;
        if (searchCount >= ProductConstant.HOT_LEVEL_4_THRESHOLD) return 4;
        if (searchCount >= ProductConstant.HOT_LEVEL_3_THRESHOLD) return 3;
        if (searchCount >= ProductConstant.HOT_LEVEL_2_THRESHOLD) return 2;
        if (searchCount >= ProductConstant.HOT_LEVEL_1_THRESHOLD) return 1;
        return 0;
    }
}
