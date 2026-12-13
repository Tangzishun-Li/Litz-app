// An illustration is displayed in the reader document, outside the book iframe.
// Only a URL that has already been decoded in this publication can be opened.
export function magnifier(changed) {
    const box=document.createElement('div')
    const picture=document.createElement('img')
    const close=document.createElement('button')
    const tip=document.createElement('div')
    box.id='magnifier'
    box.hidden=true
    box.setAttribute('role','dialog')
    box.setAttribute('aria-label','查看插图')
    box.setAttribute('aria-modal','true')
    close.textContent='关闭'
    close.onclick=hide
    picture.alt='书中插图'
    picture.draggable=false
    picture.onerror=()=>{if(!box.hidden)hide()}
    tip.textContent='双击或双指放大，拖动查看细节'
    box.append(picture,tip,close)
    document.body.append(box)
    let zoom=1,x=0,y=0,start,dragged=false,tapped=0
    function draw() {
        const w=box.clientWidth,h=box.clientHeight
        const fit=Math.min(w/(picture.naturalWidth||1),h/(picture.naturalHeight||1))
        const mx=Math.max(0,((picture.naturalWidth||0)*fit*zoom-w)/2)
        const my=Math.max(0,((picture.naturalHeight||0)*fit*zoom-h)/2)
        x=Math.min(mx,Math.max(-mx,x))
        y=Math.min(my,Math.max(-my,y))
        picture.style.transform='translate3d('+x+'px,'+y+'px,0) scale('+zoom+')'
        tip.hidden=zoom>1.03
    }
    function hide(){
        if(box.hidden)return
        box.hidden=true
        picture.removeAttribute('src')
        changed(false)
    }
    function show(img) {
        const src=img.currentSrc||img.src||img.getAttribute('href')||img.getAttributeNS('http://www.w3.org/1999/xlink','href')
        if(typeof src!=='string'||!(src.startsWith('blob:'+location.origin+'/')||/^data:image\//i.test(src)))return false
        x=y=tapped=0;zoom=1
        box.hidden=false
        picture.src=src
        picture.alt=img.getAttribute('alt')||'书中插图'
        changed(true)
        draw()
        return true
    }
    const coords=t=>{
        const a=t[0],b=t[1]||t[0]
        return {
            x:(a.clientX+b.clientX-box.clientWidth)/2,
            y:(a.clientY+b.clientY-box.clientHeight)/2,
            d:Math.hypot(a.clientX-b.clientX,a.clientY-b.clientY)
        }
    }
    function begin(t){start={point:coords(t),zoom,x,y}}
    box.addEventListener('touchstart',e=>{
        if(e.target===close)return
        dragged=e.touches.length!==1
        begin(e.touches)
    },{passive:true})
    box.addEventListener('touchmove',e=>{
        if(!start||e.target===close)return
        e.preventDefault()
        const a=start.point,p=coords(e.touches)
        if(Math.hypot(p.x-a.x,p.y-a.y)>6||p.d)dragged=true
        zoom=Math.min(7,Math.max(1,start.zoom*(a.d&&p.d?p.d/a.d:1)))
        x=p.x-(a.x-start.x)*zoom/start.zoom
        y=p.y-(a.y-start.y)*zoom/start.zoom
        draw()
    },{passive:false})
    box.addEventListener('touchend',e=>{
        if(!start||e.target===close)return
        if(e.touches.length){begin(e.touches);return}
        if(!dragged){
            const now=Date.now()
            if(now-tapped<360){
                zoom=zoom>1.05?1:2.5
                x=-start.point.x*(zoom-1)
                y=-start.point.y*(zoom-1)
                draw()
                tapped=0
            } else tapped=now
        }
        start=null
    },{passive:true})
    box.addEventListener('touchcancel',()=>{start=null},{passive:true})
    window.addEventListener('resize',()=>{if(!box.hidden)draw()})
    return {show,hide}
}
