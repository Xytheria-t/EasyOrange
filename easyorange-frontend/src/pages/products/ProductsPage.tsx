import { useVirtualizer } from '@tanstack/react-virtual';
import { Search, X } from 'lucide-react';
import { type FormEvent, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { ErrorState } from '@/components/feedback/StateDisplay';
import { FilterSidebar, type FilterState } from '@/components/product/FilterSidebar';
import { ProductCard } from '@/components/product/ProductCard';
import '@/components/product/products-grid.css';
import { ToolsPlaza, type ToolsPlazaFilter } from '@/components/product/ToolsPlaza';

import SortDropdown, { type SortOption } from '@/components/search/SortDropdown';
import { Button } from '@/components/ui/button';
import { preloadImages } from '@/components/ui/Image';
import { useCategories, useColumnCount, useInfiniteProducts, useListUrlState } from '@/hooks';
import type { Product } from '@/types';
import './products-list.css';

const SORT_OPTIONS = ['newest', 'price_asc', 'price_desc', 'popular'] as const;
type ProductSort = (typeof SORT_OPTIONS)[number];

function ProductsPage() {
    const { filters, keyword, setState: setUrlState, reset: resetUrl, setKeyword } = useListUrlState();

    const [isFilterOpen, setIsFilterOpen] = useState(false);

    const queryParams = useMemo<{
        pageSize: number;
        keyword?: string;
        categoryId?: string;
        sort?: ProductSort;
        priceMin?: number;
        priceMax?: number;
        conditions?: number[];
        hasDiscount?: boolean;
    }>(() => {
        const sortValue = filters.sort;
        const sort: ProductSort =
            sortValue && SORT_OPTIONS.includes(sortValue as ProductSort) ? (sortValue as ProductSort) : 'newest';
        return {
            pageSize: 20,
            keyword: keyword || undefined,
            categoryId: filters.category || undefined,
            sort,
            priceMin: filters.priceMin ? Number(filters.priceMin) : undefined,
            priceMax: filters.priceMax ? Number(filters.priceMax) : undefined,
            conditions: filters.conditions ? filters.conditions.split(',').map(Number) : undefined,
            hasDiscount: filters.hasDiscount === '1' || undefined,
        };
    }, [filters, keyword]);

    // 搜索词以 URL 为唯一事实源：输入框只做回显（首页搜索 / 热门标签带词进来时同步），提交写回 URL
    const [searchInput, setSearchInput] = useState(keyword);
    useEffect(() => {
        setSearchInput(keyword);
    }, [keyword]);

    const handleSearchSubmit = (e: FormEvent) => {
        e.preventDefault();
        // 空提交 = 清掉关键词回到全量列表，与 chip 清除同语义
        setKeyword(searchInput.trim());
    };

    const activeFilter: ToolsPlazaFilter = queryParams.hasDiscount ? 'discount' : 'all';

    const {
        data: infiniteData,
        isLoading,
        isError,
        error,
        refetch,
        fetchNextPage,
        hasNextPage,
        isFetchingNextPage,
    } = useInfiniteProducts(queryParams);

    const sentinelRef = useRef<HTMLDivElement>(null);

    // 从 TanStack Query 的无限查询数据中提取所有产品
    const allProducts = useMemo(() => {
        if (!infiniteData?.pages) {
            return [];
        }
        // 合并所有页面的产品数据
        return infiniteData.pages.flatMap(page => page.records ?? []);
    }, [infiniteData]);

    const total = infiniteData?.pages?.[0]?.total ?? 0;

    // 预加载图片
    useEffect(() => {
        if (allProducts.length > 0) {
            const upcomingImages = allProducts
                .slice(0, 6)
                .map((p: Product) => p.images?.[0])
                .filter(Boolean) as string[];
            preloadImages(upcomingImages, { width: 300, format: 'webp', quality: 75 }).catch(() => {});
        }
    }, [allProducts]);

    // Intersection Observer 处理无限滚动
    useEffect(() => {
        const sentinel = sentinelRef.current;
        if (!sentinel) {
            return;
        }

        const observer = new IntersectionObserver(
            ([entry]) => {
                if (entry.isIntersecting && !isFetchingNextPage && hasNextPage) {
                    fetchNextPage();
                }
            },
            { rootMargin: '1200px' }
        );

        observer.observe(sentinel);
        return () => observer.disconnect();
    }, [isFetchingNextPage, hasNextPage, fetchNextPage]);

    const { data: categories } = useCategories();
    const currentCategory = useMemo(() => {
        if (!queryParams.categoryId || !categories) {
            return null;
        }
        return categories.find(c => c.id === queryParams.categoryId) || null;
    }, [queryParams.categoryId, categories]);

    const COLUMN_COUNT = useColumnCount();

    const rows = useMemo(() => {
        const result: (Product | null)[][] = [];
        for (let i = 0; i < allProducts.length; i += COLUMN_COUNT) {
            result.push(allProducts.slice(i, i + COLUMN_COUNT));
        }
        // 添加加载占位符
        if (isFetchingNextPage && allProducts.length > 0) {
            result.push(Array(COLUMN_COUNT).fill(null));
            result.push(Array(COLUMN_COUNT).fill(null));
        }
        return result;
    }, [allProducts, COLUMN_COUNT, isFetchingNextPage]);

    const rowVirtualizer = useVirtualizer({
        count: rows.length,
        getScrollElement: () =>
            (typeof window !== 'undefined' ? window.document.documentElement : null) as HTMLElement | null,
        estimateSize: () => 520,
        overscan: 8,
    });

    const handleSortChange = useCallback(
        (sort: SortOption) => {
            setUrlState({ filters: { ...filters, sort } });
        },
        [filters, setUrlState]
    );

    const handleFilterChange = useCallback(
        (filter: ToolsPlazaFilter) => {
            if (filter === 'all') {
                const { hasDiscount, ...next } = filters;
                next.sort = 'newest';
                setUrlState({ filters: next });
            } else if (filter === 'discount') {
                setUrlState({ filters: { ...filters, hasDiscount: '1' } });
            }
        },
        [filters, setUrlState]
    );

    const handleApplyFilters = useCallback(
        (filterState: FilterState) => {
            const next: Record<string, string> = {};
            if (filters.sort) {
                next.sort = filters.sort;
            }
            if (filterState.categories.length === 1) {
                next.category = filterState.categories[0];
            }
            if (filterState.priceMin) {
                next.priceMin = String(filterState.priceMin);
            }
            if (filterState.priceMax) {
                next.priceMax = String(filterState.priceMax);
            }
            if (filterState.conditions.length > 0) {
                next.conditions = filterState.conditions.join(',');
            }
            setUrlState({ filters: next });
            setIsFilterOpen(false);
        },
        [filters, setUrlState]
    );

    const handleResetFilters = useCallback(() => {
        resetUrl();
    }, [resetUrl]);

    const handleClearCategory = useCallback(() => {
        const { category, hasDiscount, ...next } = filters;
        setUrlState({ filters: next });
    }, [filters, setUrlState]);

    // 首屏就失败且没有任何已渲染数据时，错误态优先于骨架屏
    if (isError && allProducts.length === 0) {
        return (
            <div className="products-page-wrapper">
                <div className="products-container">
                    <ErrorState
                        title="商品加载失败"
                        description={
                            error instanceof Error && error.message ? error.message : '服务暂时不可用，请稍后重试。'
                        }
                        onRetry={() => {
                            refetch();
                        }}
                    />
                </div>
            </div>
        );
    }

    if (isLoading && allProducts.length === 0) {
        return (
            <div className="products-page-wrapper">
                <div className="products-container">
                    <div className="products-toolbar">
                        <div className="results-info">
                            <div className="skeleton-line" style={{ width: 80, height: 20 }} />
                        </div>
                    </div>
                    <div className="products-grid-premium">
                        {[...Array(10)].map((_, i) => (
                            <div
                                // biome-ignore lint/suspicious/noArrayIndexKey: stable loading skeleton
                                key={i}
                                className="product-card-loading-premium"
                            >
                                <div className="product-image-loading-premium" />
                                <div className="product-info-loading">
                                    <div className="loading-line short" />
                                    <div className="loading-line" />
                                    <div className="loading-line" />
                                    <div className="loading-line short" />
                                </div>
                            </div>
                        ))}
                    </div>
                </div>
            </div>
        );
    }

    return (
        <div className="products-page-wrapper">
            <FilterSidebar
                isOpen={isFilterOpen}
                onClose={() => setIsFilterOpen(false)}
                onApplyFilters={handleApplyFilters}
                onResetFilters={handleResetFilters}
            />

            <div className="products-container">
                <ToolsPlaza onFilterChange={handleFilterChange} total={total} activeFilter={activeFilter} />

                <div className="products-toolbar">
                    <div className="results-info">
                        {currentCategory && (
                            <Button
                                variant="ghost"
                                size="sm"
                                className="results-category"
                                onClick={handleClearCategory}
                            >
                                <span className="category-label">分类：</span>
                                <span className="category-name">{currentCategory.name}</span>
                                <X size={12} className="category-clear" />
                            </Button>
                        )}
                        <span className="results-count">{total}</span>
                        <span className="results-text"> 件商品</span>
                    </div>

                    {/* 检索收敛到本页后的输入位：提交只改 URL keyword，筛选 / 排序 / 分页状态不受影响 */}
                    <form className="toolbar-search" onSubmit={handleSearchSubmit}>
                        <Search size={15} className="toolbar-search-icon" aria-hidden="true" />
                        <input
                            type="text"
                            className="toolbar-search-input"
                            placeholder="搜索商品关键词"
                            aria-label="搜索商品"
                            value={searchInput}
                            onChange={e => setSearchInput(e.target.value)}
                        />
                        <button type="submit" className="toolbar-search-btn">
                            搜索
                        </button>
                    </form>

                    <div className="toolbar-actions">
                        <Button variant="outline" className="filter-toggle-btn" onClick={() => setIsFilterOpen(true)}>
                            <svg
                                aria-hidden="true"
                                viewBox="0 0 24 24"
                                fill="none"
                                stroke="currentColor"
                                strokeWidth="2"
                            >
                                <line x1="4" y1="21" x2="4" y2="14" />
                                <line x1="4" y1="10" x2="4" y2="3" />
                                <line x1="12" y1="21" x2="12" y2="12" />
                                <line x1="12" y1="8" x2="12" y2="3" />
                                <line x1="20" y1="21" x2="20" y2="16" />
                                <line x1="20" y1="12" x2="20" y2="3" />
                            </svg>
                            <span>筛选</span>
                        </Button>

                        <SortDropdown
                            value={(queryParams.sort ?? 'newest') as SortOption}
                            options={['newest', 'price_asc', 'price_desc', 'popular']}
                            onChange={handleSortChange}
                        />
                    </div>
                </div>

                <div style={{ height: `${rowVirtualizer.getTotalSize()}px`, width: '100%', position: 'relative' }}>
                    {rowVirtualizer.getVirtualItems().map(virtualRow => {
                        const row = rows[virtualRow.index];
                        if (!row) {
                            return null;
                        }
                        return (
                            <div
                                key={virtualRow.index}
                                style={{
                                    position: 'absolute',
                                    top: 0,
                                    left: 0,
                                    width: '100%',
                                    height: virtualRow.size,
                                    transform: `translateY(${virtualRow.start}px)`,
                                    display: 'grid',
                                    gridTemplateColumns: `repeat(${COLUMN_COUNT}, 1fr)`,
                                    gap: '1.75rem',
                                    padding: '0 0 1.75rem 0',
                                }}
                            >
                                {row.map((item: Product | null, colIndex: number) =>
                                    item === null ? (
                                        <div
                                            // biome-ignore lint/suspicious/noArrayIndexKey: stable buffer row
                                            key={`buffer-${virtualRow.index}-${colIndex}`}
                                            className="product-card-loading-premium"
                                        >
                                            <div className="product-image-loading-premium" />
                                            <div className="product-info-loading">
                                                <div className="loading-line short" />
                                                <div className="loading-line" />
                                                <div className="loading-line short" />
                                            </div>
                                        </div>
                                    ) : (
                                        <ProductCard
                                            key={item.id}
                                            product={item}
                                            index={virtualRow.index * COLUMN_COUNT + colIndex}
                                        />
                                    )
                                )}
                            </div>
                        );
                    })}
                </div>

                {allProducts.length > 0 && <div ref={sentinelRef} className="scroll-sentinel" />}

                {/* 已有部分数据但后续翻页失败：就地提示，不清空已渲染内容 */}
                {isError && allProducts.length > 0 && (
                    <div role="alert" className="flex items-center justify-center gap-3 py-6 text-sm text-destructive">
                        <span>加载更多商品失败</span>
                        <Button variant="outline" size="sm" onClick={() => refetch()}>
                            重试
                        </Button>
                    </div>
                )}

                {!isLoading && !isError && allProducts.length === 0 && (
                    <div className="no-results-premium">
                        <div className="no-results-icon-premium">
                            <svg
                                aria-hidden="true"
                                viewBox="0 0 24 24"
                                fill="none"
                                stroke="currentColor"
                                strokeWidth="1.5"
                            >
                                <circle cx="11" cy="11" r="8" />
                                <path d="M21 21l-4.35-4.35" />
                                <path d="M8 8l6 6M14 8l-6 6" />
                            </svg>
                        </div>
                        <h3>未找到相关商品</h3>
                        <p>尝试调整筛选条件或搜索其他关键词</p>
                        {/* 精确检索空手而归的出口：关键词经 ?q= 带去 Agent 预填，模糊意图交给对话式找货 */}
                        <Button asChild className="no-results-ai-btn">
                            <Link to={keyword ? `/playground?q=${encodeURIComponent(keyword)}` : '/playground'}>
                                让 AI 帮你找
                            </Link>
                        </Button>
                    </div>
                )}
            </div>
        </div>
    );
}

export default ProductsPage;
