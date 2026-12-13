import { describe, it, expect, vi } from "vitest";
import { mount } from "@vue/test-utils";
import PdfPageCanvas from "../components/PdfPageCanvas.vue";
// pdfjs 的 proxy 类带私有字段，替身只能给「产品代码真正用到的形状」；
// 所以替身对象不标成 PDFDocumentProxy / PDFPageProxy，也不做断言。
// `vi.fn<T>()` 的 T 是替身自己的函数形状（`vitest/require-mock-type-parameters` 要求显式给）。
type MockRenderTask = { promise: Promise<void>; cancel: () => void };
type MockPage = {
    getViewport: (params: { scale: number }) => { width: number; height: number };
    render: () => MockRenderTask;
};
type MockDocument = { numPages: number; getPage: () => Promise<MockPage> };

vi.mock("pdfjs-dist", () => ({
    default: {
        GlobalWorkerOptions: { workerSrc: "" },
        getDocument: vi.fn<() => { promise: Promise<MockDocument> }>(() => ({
            promise: Promise.resolve({
                numPages: 5,
                getPage: vi.fn<() => Promise<MockPage>>(() =>
                    Promise.resolve({
                        getViewport: vi.fn<
                            (params: { scale: number }) => { width: number; height: number }
                        >((params) => ({
                            width: Math.round(612 * params.scale),
                            height: Math.round(792 * params.scale),
                        })),
                        render: vi.fn<() => MockRenderTask>(() => ({
                            promise: Promise.resolve(),
                            cancel: vi.fn<() => void>(),
                        })),
                    }),
                ),
            }),
        })),
    },
}));

describe("PdfPageCanvas", () => {
    it("renders container div", () => {
        const wrapper = mount(PdfPageCanvas, {
            props: { pdfDoc: null, pageNum: 1, scale: 1.0 },
        });
        expect(wrapper.find("div").exists()).toBe(true);
    });

    it("accepts pageNum and scale props", () => {
        const wrapper = mount(PdfPageCanvas, {
            props: { pdfDoc: null, pageNum: 3, scale: 1.5 },
        });
        expect(wrapper.props("pageNum")).toBe(3);
        expect(wrapper.props("scale")).toBe(1.5);
    });
});
