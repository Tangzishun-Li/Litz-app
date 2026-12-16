import './foliate/view.js'
import {magnifier} from './illustration.js'
import {Overlayer} from './foliate/overlayer.js'
import {EPUB} from './foliate/epub.js'
import {textWalker} from './foliate/text-walker.js'
import {searchMatcher} from './foliate/search.js'

const view=document.createElement('foliate-view')
document.body.append(view)
let port, index, book, style, notes=[], toc=[], paint=[], last={}, cancelled=0, searchHit
let currentSelection='', ready=false, loading, reflowing=false
const tell=(type,data={})=>port?.postMessage(JSON.stringify({type,...data}))
const picture=magnifier(active=>tell('picture',{active}))
const warn=message=>tell('notice',{message})
const bound=(v,a,b)=>Math.min(b,Math.max(a,Number(v)||0))
const delay=t=>new Promise(resolve=>setTimeout(resolve,t))
const get=async path=>{
    const res=await fetch(path)
    if(!res.ok) throw Error('missing')
    return res
}
const plain=val=> typeof val==='string' ? val : (val?.name??Object.values(val??{}).find(x=>typeof x==='string')??'')
const on=(name,fn)=>view.addEventListener(name,e=>fn(e.detail,e))
const labels=new Map()
const headings=new Map(), spans=new Map()
const label=i=>labels.get(i)||index.pages[i]?.[0]||('第 '+(i+1)+' 节')
const parse=s=>new DOMParser().parseFromString(s,'text/html')
const title=val=>String(val??'').replace(/\s+/g,' ').trim().slice(0,180)

function flatBook() {
    const wrap=raw=>'<!doctype html><html lang="zh"><head><meta charset="utf-8"></head><body>'+raw+'</body></html>'
    // Keep only a few local chapters. Missing serial chapters must never trigger a download.
    const resident = new Map()
    const getPart = i => {
        let html = resident.get(i)
        if (html) {
            resident.delete(i)
            resident.set(i,html)
            return html
        }
        html = get('/part/'+i).then(r=>r.text()).then(wrap)
        resident.set(i,html)
        html.catch(()=>{if(resident.get(i)===html)resident.delete(i)})
        if (resident.size>3) resident.delete(resident.keys().next().value)
        return html
    }
    const sections=index.pages.map(([name,path,size],i)=>{
        let src
        return {
            id:''+i,size:size||1,linear:'yes',
            warm:()=>{if(size<1000000&&size>1)getPart(i).catch(()=>{})},
            createDocument:async()=>parse(await getPart(i)),
            load:async()=>{
                try{
                    return src??=URL.createObjectURL(new Blob([await getPart(i)],{type:'text/html;charset=UTF-8'}))
                }catch{
                    if(index.kind==='连载')tell('missing',{i})
                    else warn('无法读取这一节，请检查原文件。')
                    throw Error('missing chapter')
                }
            },
            unload(){if(src) URL.revokeObjectURL(src);src=null},
            resolveHref:href=>href[0]==='#' ? i+href : href,
        }
    })
    const splitTOCHref=href=>href.split('#')
    const getTOCFragment=(doc,id)=>doc.getElementById(id)
    return {
        metadata:{title:index.title,language:'zh-Hans',author:index.author},
        sections,toc:index.pages.map(([name],i)=>({label:name,href:''+i})),
        splitTOCHref,getTOCFragment,isExternal:href=>/^[a-z]+:|^\/\//i.test(href),
        resolveHref(href){
            const [i,id]=splitTOCHref(href)
            return {index:parseInt(i)||0,anchor:id?doc=>getTOCFragment(doc,id):0}
        }
    }
}

async function makeEPUB(){
    const map=new Map(index.zip.map(([name,size],i)=>[name,{i,size}]))
    const entry=path=>map.get(path)??map.get(path?.normalize?.('NFC'))
    // A publication is immutable while open. Keep small, unmodified ZIP entries only in
    // this document, including a single shared read if prefetch and navigation coincide.
    // Blobs, signed locations and live documents remain owned by their original loaders.
    const resident=new Map()
    let size=0
    const read=async path=>{
        const ref=entry(path)
        if(!ref)return null
        const load=async()=>(await get('/entry/'+ref.i)).arrayBuffer()
        if(!(ref.size>0&&ref.size<=1024*1024))return load()
        const previous=resident.get(ref.i)
        if(previous){
            resident.delete(ref.i)
            resident.set(ref.i,previous)
            return previous
        }
        while(resident.size>=32||size+ref.size>4*1024*1024){
            const oldest=resident.keys().next().value
            resident.delete(oldest)
            size-=index.zip[oldest][1]
        }
        const pending=load().catch(error=>{
            if(resident.get(ref.i)===pending){
                resident.delete(ref.i)
                size-=ref.size
            }
            throw error
        })
        size+=ref.size
        resident.set(ref.i,pending)
        return pending
    }
    const loader={
        loadText:async path=>{
            const data=await read(path)
            if(!data)return null
            let str=new TextDecoder().decode(data)
            if(path==='META-INF/container.xml') {
                str=str.replace(/<container(?=\s|>)(?![^>]*\sxmlns=)/i,'<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container"')
                  .replace(/<rootfile(?=\s)(?![^>]*media-type=)/gi,'<rootfile media-type="application/oebps-package+xml"')
            }
            if(/\.opf$/i.test(path)) {
                str=str.replace(/<package(?=\s|>)(?![^>]*\sxmlns=)/i,'<package xmlns="http://www.idpf.org/2007/opf"')
                // A handful of older personal exports omit the manifest type.
                str=str.replace(/<item\s[^>]*?href=["'][^"']+\.(?:x?html?|xml)["'][^>]*>/gi,
                    x=>/media-type\s*=/.test(x)?x:x.replace('<item ','<item media-type="text/html" '))
            }
            return str
        },
        loadBlob:async(path,type)=>{
            const bytes=await read(path)
            return bytes?new Blob([bytes],{type}):null
        },
        getSize:path=>entry(path)?.size??0
    }
    const result=await new EPUB(loader).init(index.publication)
    // Prepare at most one sandboxed chapter. Large or image-heavy publications
    // keep on-demand layout. These bytes are local ZIP entries, never remote URLs.
    const light=index.zip.reduce((sum,[file,n])=>sum+(/\.x?html?$/i.test(file)?0:Math.max(0,n)),0)<8*1024*1024
    for(const section of result.sections){
        if(section.linear!=='no'&&section.size>0&&section.size<512*1024){
            section.preparable=light&&section.size<192*1024&&/\.x?html?$/i.test(section.id)
            if(!section.preparable)section.warm=()=>read(section.id).catch(()=>{})
        }
    }
    // Headings without an author ID have a tag and ordinal. Resolve these only in memory:
    // changing the book's nodes/IDs would change existing EPUB CFI anchors.
    const virtual=new Map(), fragments=new Map()
    for (const row of result.toc??[]) {
        if(!row.derived||!row.tag||!/^p$|^h[1-6]$/.test(row.tag)||!Number.isInteger(row.ordinal))continue
        const fragment=row.href.split('#')[1]
        if(!/^litz-auto-\d+$/.test(fragment))continue
        const locate=doc=>doc.getElementsByTagName(row.tag)[row.ordinal]??null
        virtual.set(row.href,locate)
        fragments.set(fragment,locate)
    }
    if(virtual.size) {
        const resolve=result.resolveHref.bind(result), getFragment=result.getTOCFragment.bind(result)
        result.resolveHref=href=>{
            const ref=resolve(href)
            if(!ref||!virtual.has(href))return ref
            return {...ref, anchor:doc=>virtual.get(href)(doc)??0}
        }
        result.getTOCFragment=(doc,id)=>fragments.has(id)?fragments.get(id)(doc):getFragment(doc,id)
    }
    result.transformTarget.addEventListener('load',({detail})=>{if(detail.isScript)detail.allow=false})
    return result
}

async function createBook(fallback){
    if(index.kind==='EPUB'&&!fallback)return makeEPUB()
    if(['MOBI','AZW3','AZW','FB2'].includes(index.kind)){
        const file=await(await get('/original')).blob()
        if(index.kind==='FB2'){
            const {makeFB2}=await import('./foliate/fb2.js')
            return makeFB2(file)
        }
        const {MOBI}=await import('./foliate/mobi.js')
        const {unzlibSync}=await import('./foliate/vendor/fflate.js')
        return new MOBI({unzlib:unzlibSync}).open(file)
    }
    return flatBook()
}

function css(){
    const s=style
    const font=['"WenKai"','"WenKai Medium"','sans-serif','serif','inherit','"UserBook"'][s.family]
    const base='@font-face{font-family:"WenKai";src:url(https://paper.invalid/type/regular)}'+
        '@font-face{font-family:"WenKai Medium";src:url(https://paper.invalid/type/medium)}'+
        '@font-face{font-family:"UserBook";src:url(https://paper.invalid/type/custom)}'+
        '::selection{background:#82a5e787} html,body{overflow-wrap:anywhere;-webkit-text-size-adjust:100%;touch-action:manipulation;}'+
        'html,body{background:'+s.bg+'!important;color:'+s.ink+'!important}'+
        'img,svg,video,table{max-width:100%!important} table{border-collapse:collapse} td,th {border:1px solid #83838370;padding:.25em}'+
        'pre,code{white-space:pre-wrap;word-break:break-all} pre{background:#90909017;padding:.75em} '+
        'a{color:inherit!important;text-decoration:underline;text-decoration-color:#819bce} '+
        'h1,h2,h3,h4{break-after:avoid;font-weight:600} blockquote{margin-inline:1em;border-inline-start:2px solid #b5a47c;padding-inline-start:1em}'
    if(s.original)return base
    const type = (s.family===4?'':'font-family:'+font+',sans-serif!important;')+
        (s.bold?'font-weight:700!important;':'')+'line-height:'+(s.line/100)+'!important;letter-spacing:'+(s.spacing/25)+'em!important;'
    const illustrations=s.vertical?
        'figure{float:none!important;display:block!important;writing-mode:horizontal-tb!important;width:41vw!important;'+
        'margin:auto 1em!important;max-height:88vh!important;break-inside:avoid!important;text-align:center!important}'+
        'img,svg{float:none!important;max-height:75vh!important;height:auto!important;object-fit:contain!important}'+
        'figure img{max-width:100%!important;width:100%!important}figure figcaption{font-size:.7em!important}':''
    return base+illustrations+
        'html,body{font-size:'+s.size+'px!important;'+type+(s.vertical?'writing-mode:vertical-rl!important;':'')+'}'+
        'body :where(p,span,section,article,div,li,td,blockquote,dd,dt){'+type+'font-size:1em!important;color:inherit!important;background-color:transparent!important}'+
        'body p{margin-block:0 '+(s.gap/100)+'em!important;text-indent:'+s.indent+'em!important;text-align:'+(s.align?'justify':'start')+'!important;widows:1;orphans:1}'+
        'p:has(>img),figure p,td p,li p{text-indent:0!important} h1,h2,h3{'+type+
        'font-size:'+((s.titleScale??124)/100)+'em!important;margin-block:.36em '+((s.titleGap??125)/100)+'em!important}'+
        'h1,h2,h3,h4{color:inherit!important} rt{font-size:.5em} '
}

const original=new WeakMap()
let opencc, convert, replacements=[]
async function prepareText(){
    convert=null
    if(style.convert){
        opencc??=new Promise((ok,bad)=>{
            const node=document.createElement('script')
            node.src='/reader/opencc.js';node.addEventListener('load',ok);node.addEventListener('error',bad)
            document.head.append(node)
        })
        await opencc
        convert=OpenCC.Converter(style.convert===1?{from:'tw',to:'cn'}:{from:'cn',to:'tw'})
    }
    replacements=style.clean.split('\n').filter(x=>x.indexOf('=>')>0).slice(0,100)
        .map(x=>[x.slice(0,x.indexOf('=>')),x.slice(x.indexOf('=>')+2)])
}
const processed = new WeakSet()
function process(doc){
    if(!doc?.body || (!convert && !replacements.length && !processed.has(doc)))return
    processed.add(doc)
    const iter=doc.createTreeWalker(doc.body,NodeFilter.SHOW_TEXT)
    for(let n=iter.nextNode();n;n=iter.nextNode()){
        if(n.parentElement.closest('style,script,code,pre,svg'))continue
        if(!original.has(n))original.set(n,n.data)
        let out=original.get(n)
        if(convert)out=convert(out)
        const limit=out.length*3+4096
        for(const [a,b] of replacements){
            if((b.length/a.length)*out.length>4000000)continue
            const next=out.split(a).join(b)
            if(next.length<limit)out=next
        }
        if(out!==n.data)n.data=out
    }
}

function typeset(){
    const r=view.renderer
    document.body.style.background=style.bg
    if(view.isFixedLayout)return
    r.setAttribute('max-column-count','1')
    r.setAttribute('max-inline-size','900px')
    r.setAttribute('max-block-size','4000px')
    // ReadingRoom reserves only the asymmetric part outside the WebView.
    const horizontal=style.right>=0?Math.min(style.side,style.right):style.side
    const vertical=style.bottom>=0?Math.min(style.margin,style.bottom):style.margin
    r.setAttribute('gap',Math.min(38,100*horizontal/Math.max(200,innerWidth))+'%')
    r.setAttribute('margin',vertical+'px')
    r.setAttribute('turn-ms',style.turnMs||110)
    r.toggleAttribute('animated',style.animate)
    r.setAttribute('flow',style.scrolling?'scrolled':'paginated')
    const split=!style.scrolling&&!style.original&&headings.size
        ? ' [data-litz-chapter]{break-before:column!important;-webkit-column-break-before:always!important;break-after:avoid!important;}' : ''
    r.setStyles(css()+split)
    for(const {doc} of r.getContents())process(doc)
    r.render()
}

// Resolve only the two boundaries around this page. They use the renderer's own
// rect-to-page calculation so relayout, rotation, RTL and new font sizes stay aligned.
function pageCounter(r,i,item,range){
    const pages=r.pages-2
    const page=bound(r.page,1,pages)
    const fallback=page+' / '+pages
    const doc=range?.startContainer?.ownerDocument
    const span=spans.get(item?.href)
    if(!doc||!span||span.i!==i||!r.pageForAnchor)return fallback
    const first=r.pageForAnchor(book.getTOCFragment(doc,span.id))
    if(!first)return fallback
    const next=span.until?r.pageForAnchor(book.getTOCFragment(doc,span.until)):pages+1
    if(!next||page<first||page>=next||next<=first)return fallback
    return (page-first+1)+' / '+(next-first)
}

let warming=-1, projectedRange
function where({section,cfi,fraction,range,tocItem}){
    const r=view.renderer
    const i=section?.current??r.getContents()[0]?.index??0
    const total=book.sections.length
    const labelText=title(tocItem?.label)||(headings.has(i)?'卷首':label(i))
    const paged=!view.isFixedLayout&&!r.scrolled&&r.pages>=3
    const counter=paged ? pageCounter(r,i,tocItem,range)
        : view.isFixedLayout?(i+1)+' / '+total:Math.round(bound(100*r.start/Math.max(1,r.viewSize-r.size),0,100))+'%'
    const percent=Math.round(bound((Number.isFinite(fraction)?fraction:i/total)*100,0,100))
    last={section:i,tocHref:tocItem?.href||'',cfi:cfi||'',percent,title:labelText,counter,excerpt:title(range?.toString()).slice(0,96),canBack:view.history.canGoBack}
    projectedRange=range
    tell('position',last)
    if (i!==warming){
        warming=i
        const next=book.sections[i+1]
        if(next?.warm)setTimeout(()=>{if(warming===i)next.warm()},80)
    }
}

function selection(doc,i){
    const sel=doc.getSelection()
    if(!sel?.rangeCount||sel.isCollapsed||!sel.toString().trim()){
        if(currentSelection)tell('unselect')
        currentSelection=''
        return
    }
    const cfi=view.getCFI(i,sel.getRangeAt(0))
    if(cfi===currentSelection)return
    currentSelection=cfi
    tell('selection',{...last,section:i,cfi,quote:sel.toString().slice(0,15000)})
}

let annotationTime=0, tapTime=0
on('load',({doc,index:i})=>{
    // Only mark recovered boundaries. No inserted DOM nodes or changed IDs.
    for(const span of headings.get(i)??[]){
        const el=book.getTOCFragment(doc,span.id)
        if(el)el.setAttribute('data-litz-chapter','')
    }
    process(doc)
    let timer
    doc.addEventListener('selectionchange',()=>{
        clearTimeout(timer)
        timer=setTimeout(()=>selection(doc,i),180)
    })
    let down=0,moved=false,px=0,py=0,top=false,bottom=false,multi=false
    doc.addEventListener('touchstart',e=>{
        down=Date.now()
        moved=multi=e.touches.length>1
        const r=view.renderer
        top=r.scrolled&&r.start<3
        bottom=r.scrolled&&r.viewSize-r.end<3
        px=e.touches[0].screenX
        py=e.touches[0].screenY
    },{passive:true})
    doc.addEventListener('touchmove',e=>{
        if(e.touches.length!==1)multi=true
        if(e.touches.length!==1||Math.hypot(e.touches[0].screenX-px,e.touches[0].screenY-py)>11)moved=true
    },{passive:true})
    // Only a fresh swipe from the edge should cross chapters. A fling that reaches the end should stop there.
    doc.addEventListener('touchend',e=>{
        if(!view.renderer.scrolled||!moved||multi||currentSelection||Date.now()-down>900||!e.changedTouches.length)return
        const t=e.changedTouches[0]
        const dy=py-t.screenY,dx=t.screenX-px
        const vertical=view.renderer.sideProp==='width'
        const primary=vertical?dx:dy
        if(Math.abs(primary)<54||Math.abs(primary)<1.25*Math.abs(vertical?dy:dx))return
        if(bottom&&primary>0)view.next()
        else if(top&&primary<0)view.prev()
    },{passive:true})
    doc.addEventListener('click',e=>{
        if(e.target.closest('a,details,summary')||moved||!doc.getSelection()?.isCollapsed||currentSelection)return
        if(down&&Date.now()-down>650)return
        const img=e.target.closest('img,image')
        if(!view.isFixedLayout&&img&&picture.show(img))return
        const x=e.screenX/(screen.width||innerWidth)
        const y=e.screenY/(screen.height||innerHeight)
        setTimeout(()=>{
            if(Date.now()-annotationTime<230||Date.now()-tapTime<65)return
            tapTime=Date.now()
            tell('tap',{x,y})
        },0)
    })
    doc.addEventListener('dblclick',e=>{
        const img=e.target.closest('img,image')
        if(view.isFixedLayout&&img)picture.show(img)
    })
})
on('relocate',location=>{if(!reflowing)where(location)})
on('external-link',({a},e)=>{
    e.preventDefault()
    const href=a.getAttribute('href')??''
    if(/^https?:\/\//i.test(href)) tell('external',{href:href.slice(0,4096)})
})
on('link',({a,href},e)=>{
    const type=(a.getAttribute('epub:type')||'')+' '+(a.getAttribute('role')||'')+' '+(a.className||'')
    if(/noteref|footnote|endnote/iu.test(type)||a.closest('sup')||a.querySelector('sup')){
        e.preventDefault()
        ;(async()=>{
            const target=await book.resolveHref(href)
            const doc=await book.sections[target.index].createDocument()
            const node=target.anchor(doc)
            const content=node?.closest?.('aside,li,p')??node
            const text=content?.textContent?.trim()?.replace(/(?:返回(?:原文)?|↩|↵)$/, '').trim()
            if(text)tell('footnote',{text:text.slice(0,12000),href})
            else await view.goTo(href)
        })().catch(()=>view.goTo(href))
    }
})
on('draw-annotation',({draw,annotation})=>draw(Overlayer.highlight,{color:annotation.color}))
on('show-annotation',({value})=>{annotationTime=Date.now();tell('edit',{cfi:value})})
const drawn=note=>({value:note.cfi,color:paint[note.color]})
const markOne=n=>view.addAnnotation(drawn(n)).catch(()=>{})
on('create-overlay',({index})=>{
    setTimeout(()=>{
        for(const n of notes)if(n.section===index&&n.cfi&&!n.bookmark)markOne(n)
    },1)
})

async function search(m){
    const token=++cancelled
    const matches=searchMatcher(textWalker,{defaultLocale:'zh',matchDiacritics:true,matchCase:m.exact})
    let found=0,skipped=0
    const sections=book.sections
    const start=m.here?(last.section??0):0,end=m.here?start+1:sections.length
    for(let i=start;i<end&&token===cancelled;i++){
        const rows=[]
        try {
            const doc=await sections[i].createDocument()
            if(token!==cancelled)return
            process(doc)
            for(const {range,excerpt} of matches(doc,m.query)){
                const cfi=view.getCFI(i,range)
                rows.push({i,cfi,text:excerpt.pre+'【'+excerpt.match+'】'+excerpt.post,label:label(i)})
                if(++found>=600)break
            }
        }catch{skipped++}
        if(token!==cancelled)return
        if(rows.length||i%15===0)tell('matches',{rows,progress:Math.round((i+1-start)*100/(end-start)),token:m.token})
        if(found>=600)break
        if(i%10===0)await delay(0)
    }
    if(token===cancelled)tell('searched',{found,skipped,token:m.token})
}
async function goTo(target,highlight){
    if(searchHit)await view.deleteAnnotation(searchHit).catch(()=>{})
    searchHit=null
    view.deselect()
    await view.goTo(target)
    if(highlight){
        searchHit={value:'foliate-search:'+target}
        await view.addAnnotation(searchHit).catch(()=>{})
    }
}

function chapters(){
    const list=[]
    const visit=(entries,depth=0)=>{
        if(!Array.isArray(entries)||depth>12)return
        for (const it of entries) {
            if(list.length>=30000)break
            if(it.href!=null) {
                try{
                    const ref=book.resolveHref(it.href)
                    if(Number.isInteger(ref?.index)&&ref.index>=0&&ref.index<book.sections.length) {
                        list.push({i:ref.index,label:title(it.label),href:String(it.href),depth})
                        if(it.derived) {
                            const id=it.href.split('#')[1]
                            const group=headings.get(ref.index)??[]
                            if(id) {
                                if(group.length)group[group.length-1].until=id
                                const span={i:ref.index,id}
                                group.push(span)
                                headings.set(ref.index,group)
                                spans.set(it.href,span)
                            }
                        }
                    }
                }catch{}
            }
            visit(it.subitems,depth+1)
        }
    }
    visit(book.toc)
    if(!list.length) return book.sections.map((_,i)=>({i,label:index.pages[i]?.[0]||('第 '+(i+1)+' 节'),href:'',depth:0}))
    return list
}

async function init(m){
    style=m.style;notes=m.notes;paint=m.paint
    index=await (await get('/index')).json()
    book=await createBook(m.fallback)
    if(!book.sections?.length)throw Error('no book')
    await prepareText()
    await view.open(book)
    // In WebView an initially zero-height container may stay collapsed across a shadow root.
    function resize(){
        view.style.height=innerHeight+'px'
        view.renderer.style.height=innerHeight+'px'
        view.renderer.style.width=innerWidth+'px'
    }
    resize()
    window.addEventListener('resize',resize)
    toc=chapters()
    for(const entry of toc)if(!labels.has(entry.i))labels.set(entry.i,entry.label)
    tell('toc',{items:toc,count:book.sections.length,author:plain([book.metadata?.author].flat()[0]),title:plain(book.metadata?.title)})
    typeset()
    const i=bound(m.section,0,book.sections.length-1)
    if(m.location?.startsWith('epubcfi(')&&!m.fallback){
        try{await view.init({lastLocation:m.location})}catch{}
    }
    if(!view.lastLocation)await view.goTo(i)
    if(m.offset>0&&!m.location&&!view.isFixedLayout) {
        const anchor=bound(m.offset/window.devicePixelRatio/Math.max(1,view.renderer.viewSize),0,.995)
        await view.renderer.goTo({index:i,anchor})
    }
    if(!view.lastLocation)throw Error('no layout')
    ready=true
    tell('ready',{fixed:view.isFixedLayout,source:book.source||''})
    if(m.query)search({query:m.query,token:0})
}

// WebMessagePort orders delivery, not completion. Keep the 45 ms style debounce,
// but never let a later jump overtake it or coalesce styles across that jump.
// Searches and their cancellation must remain independent of the layout queue.
let navigation=Promise.resolve(), pendingStyle
function dispatch(m){
    if(m.type==='style'){
        const quiet=delay(45)
        if(pendingStyle){
            pendingStyle.style=m.style
            pendingStyle.quiet=quiet
            return Promise.resolve()
        }
        pendingStyle=m
        m.quiet=quiet
    }else if(['go','turn','percent','history'].includes(m.type))pendingStyle=null
    else return receive(m)
    // Each command reports its own error to the port. Allow the next one to recover.
    const run=()=>receive(m)
    navigation=navigation.then(run,run)
    return navigation
}

async function receive(m){
    if(m.type==='init'){
        loading=init(m)
        return loading
    }
    if(!ready)await loading
    switch(m.type) {
        case 'style':{
            const prev=style
            let next,reflow
            do{
                next=m.style
                reflow=['paper','family','size','line','gap','side','margin','spacing','indent','align','bold',
                    'convert','scrolling','original','vertical','clean','paperColor','inkColor','bg','ink']
                    .some(k=>prev[k]!==next[k])
                if(reflow)await m.quiet
            }while(next!==m.style)
            if(pendingStyle===m)pendingStyle=null
            style=next
            if(style.convert!==prev.convert||style.clean!==prev.clean)await prepareText()
            if(reflow){
                // Setting width and flow can each emit a synchronous relocation before
                // the new CSS is installed. Publish only the last actual location.
                const before=view.lastLocation
                reflowing=true
                try{typeset()}finally{reflowing=false}
                if(view.lastLocation&&view.lastLocation!==before)where(view.lastLocation)
            }else{
                view.renderer.toggleAttribute('animated',style.animate)
                view.renderer.setAttribute('turn-ms',style.turnMs||110)
            }
            break
        }
        case 'notes':
            for(const n of notes)if(n.cfi&&!n.bookmark)await view.deleteAnnotation(drawn(n)).catch(()=>{})
            notes=m.notes
            for(const n of notes)if(n.cfi&&!n.bookmark)await markOne(n)
            break
        case 'cast-page': {
            // The link sees the renderer's current range only. Never pass chapter HTML,
            // resources, CFI metadata or document links to the remote browser.
            const range=projectedRange, images=[]
            const doc=range?.startContainer?.ownerDocument
            if(doc&&range){
                for(const img of doc.images){
                    if(images.length===2)break
                    try{
                        if(!img.complete||img.naturalWidth<48||!range.intersectsNode(img))continue
                        const factor=Math.min(1,1024/Math.max(img.naturalWidth,img.naturalHeight))
                        const canvas=document.createElement('canvas')
                        canvas.width=Math.floor(img.naturalWidth*factor)
                        canvas.height=Math.floor(img.naturalHeight*factor)
                        const ctx=canvas.getContext('2d')
                        ctx.fillStyle='#fff'
                        ctx.fillRect(0,0,canvas.width,canvas.height)
                        ctx.drawImage(img,0,0,canvas.width,canvas.height)
                        const jpeg=canvas.toDataURL('image/jpeg',.82).split(',')[1]
                        if(jpeg && jpeg.length<=1300000)images.push(jpeg)
                    }catch{}
                }
            }
            tell('cast-page',{section:last.section,cfi:last.cfi,sequence:m.sequence,
                body:(range?.toString()||'').slice(0,48000),images})
            return
        }
        case 'turn':return m.next?view.next():view.prev()
        case 'go':return goTo(m.cfi||m.href||m.section,m.hit)
        case 'percent':return view.goToFraction(bound(m.value/100,0,.99999))
        case 'history':return view.history.back()
        case 'close-picture':return picture.hide()
        case 'deselect':return view.deselect()
        case 'search':return search(m)
        case 'stop':cancelled++;break
    }
}
window.addEventListener('message',ev=>{
    if(port||ev.data!=='paper'||ev.ports.length!==1)return
    port=ev.ports[0]
    window.addEventListener('error',e=>{
        if(!ready)tell('error',{message:'书内页面加载异常，请检查文件。',code:(e.message||'')+' '+e.filename+':'+e.lineno})
    })
    port.onmessage=event=>{
        const m=JSON.parse(event.data)
        dispatch(m).catch(err=>{
            if(m.type==='init')tell('error',{message:'排版未完成，请检查文档或切换阅读模式。',code:(err?.name||'')+' '+String(err?.stack||err).split('\n').slice(0,3).join(' ').slice(0,260)})
            else warn('此处暂时无法定位，请尝试从目录跳转。')
        })
    }
},{once:true})
