import type { ReactNode } from 'react';

function Svg({ children }: { children: ReactNode }) {
    return (
        <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor"
             strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            {children}
        </svg>
    );
}

export const HandIcon = () => (
    <Svg><path d="M8 13V5.5a1.5 1.5 0 0 1 3 0V12" /><path d="M11 11.5V4a1.5 1.5 0 0 1 3 0v7.5" />
        <path d="M14 11.5V6a1.5 1.5 0 0 1 3 0v8a6 6 0 0 1-6 6h-.6a6 6 0 0 1-4.7-2.3L3.4 14.3a1.6 1.6 0 0 1 2.4-2.1L8 14" /></Svg>
);
export const PenIcon = () => (
    <Svg><path d="M4 20l1.2-4.4L15.6 5.2a2 2 0 0 1 2.8 0l.4.4a2 2 0 0 1 0 2.8L8.4 18.8z" /><path d="M13.5 7.5l3 3" /></Svg>
);
export const RectangleIcon = () => (<Svg><rect x="4" y="6" width="16" height="12" rx="2" /></Svg>);
export const DiamondIcon = () => (<Svg><path d="M12 3.5l8.5 8.5-8.5 8.5L3.5 12z" /></Svg>);
export const EllipseIcon = () => (<Svg><ellipse cx="12" cy="12" rx="8.5" ry="7" /></Svg>);
export const ArrowIcon = () => (<Svg><path d="M5 19L19 5" /><path d="M10 5h9v9" /></Svg>);
export const LineIcon = () => (<Svg><path d="M5 19L19 5" /></Svg>);
export const EraserIcon = () => (
    <Svg><path d="M8.5 19.5h11" /><path d="M5.6 15.4l8.8-8.8a2 2 0 0 1 2.8 0l1.2 1.2a2 2 0 0 1 0 2.8L11 18H8.2z" /><path d="M9.5 11.5l3 3" /></Svg>
);
export const UndoIcon = () => (<Svg><path d="M9 14L4 9l5-5" /><path d="M4 9h10.5a5.5 5.5 0 0 1 0 11H11" /></Svg>);
export const RedoIcon = () => (<Svg><path d="M15 14l5-5-5-5" /><path d="M20 9H9.5a5.5 5.5 0 0 0 0 11H13" /></Svg>);
export const MenuIcon = () => (<Svg><path d="M4 7h16M4 12h16M4 17h16" /></Svg>);
export const MinusIcon = () => (<Svg><path d="M6 12h12" /></Svg>);
export const PlusIcon = () => (<Svg><path d="M12 6v12M6 12h12" /></Svg>);
export const TrashIcon = () => (
    <Svg><path d="M4 7h16" /><path d="M9 7V4.5h6V7" /><path d="M6.5 7l1 12.5h9l1-12.5" /></Svg>
);
export const BackIcon = () => (<Svg><path d="M10 6l-6 6 6 6" /><path d="M4 12h16" /></Svg>);
export const FitIcon = () => (<Svg><path d="M4 9V4h5M20 9V4h-5M4 15v5h5M20 15v5h-5" /></Svg>);
export const StencilIcon = () => (
    <Svg><rect x="3.5" y="3.5" width="17" height="17" rx="2.5" /><path d="M12 16.5s-4.2-2.4-4.2-5.1a2.2 2.2 0 0 1 4.2-.9 2.2 2.2 0 0 1 4.2.9c0 2.7-4.2 5.1-4.2 5.1z" /></Svg>
);
