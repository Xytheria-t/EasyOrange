import { AlertCircle, Camera, Loader2, RefreshCw } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Textarea } from '@/components/ui/textarea';
import './ai-components.css';

interface AiPhotoCaptureProps {
    onAnalyze: () => void;
    isLoading: boolean;
    hasImages: boolean;
    /** 卖家备注 — 补照片看不出的型号 / 维修史 / 配件 / 心理价 */
    sellerNote: string;
    onSellerNoteChange: (value: string) => void;
    /** 最近一次识别失败的文案（持久展示 + 重试入口；重新发起或成功后由 hook 清除） */
    failure?: string | null;
}

export function AiPhotoCapture({
    onAnalyze,
    isLoading,
    hasImages,
    sellerNote,
    onSellerNoteChange,
    failure,
}: AiPhotoCaptureProps) {
    if (!hasImages) {
        return null;
    }

    return (
        <div className="ai-photo-capture">
            <label className="ai-note-field" htmlFor="seller-note">
                <span className="ai-note-label">补充说明（选填）</span>
                <Textarea
                    id="seller-note"
                    className="ai-note-input"
                    value={sellerNote}
                    onChange={e => onSellerNoteChange(e.target.value)}
                    maxLength={500}
                    rows={2}
                    placeholder="照片看不出的信息：型号、购买年份、维修史、配件、心理价"
                    disabled={isLoading}
                />
            </label>
            <Button className="ai-photo-btn" onClick={onAnalyze} disabled={isLoading}>
                {isLoading ? (
                    <>
                        <Loader2 size={16} className="animate-spin" />
                        正在识别...
                    </>
                ) : (
                    <>
                        <Camera size={16} />
                        AI 智能识别
                    </>
                )}
            </Button>
            {/* 后端 prompt 明确「画面中没有地点信息就返回空串」，商品图推不出地点，
                前端空值保护也不会回填 —— 承诺里不放做不到的字段 */}
            <p className="ai-photo-hint">
                一键识别商品信息，自动填写名称、描述、价格、类别和成色；补充说明能提高准确率
            </p>
            {/* 失败只弹 toast 的话，用户转身就忘 —— 持久错误条把「失败了」钉在识别按钮旁，
                重试就是同一动作（onAnalyze），不再多一个回调形态 */}
            {failure && !isLoading && (
                <p className="ai-photo-failure" role="alert">
                    <AlertCircle size={13} aria-hidden="true" />
                    <span>{failure}</span>
                    <button type="button" className="ai-photo-retry" onClick={onAnalyze}>
                        <RefreshCw size={12} aria-hidden="true" />
                        重试
                    </button>
                </p>
            )}
        </div>
    );
}
