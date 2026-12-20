import { memo } from 'react';

export const HomeBackground = memo(() => {
    return (
        <>
            <img
                src="/assets/Home/Left.png"
                alt=""
                className="patchwork-left"
                style={{ willChange: 'transform' }}
            />
            <div className="patchwork-right">
                <img src="/assets/Home/right-top.png" alt="" className="patchwork-right-top" />
                <img src="/assets/Home/right-bottom.png" alt="" className="patchwork-right-bottom" />
            </div>
        </>
    );
});
