package dev.sweepwave.poc.geometry

/**
 * Experimental display-only reduction of already clipped line primitives.
 * Merge only adjacent, exactly touching segments wholly inside one pixel column.
 * Keep crossing segments and singleton segments unchanged. No missing-data bridge,
 * no wrap bridge, no sample-store changes. A merged run retains its y extrema,
 * but not the subpixel x positions or intra-column temporal order.
 */
object PixelEnvelope {
    fun reduceInPlace(lines:FloatArray,count:Int,width:Int):Int {
        require(count in 0..lines.size && count%4==0 && width in 1..4096)
        var read=0;var write=0
        fun column(x:Float)=x.toInt().coerceIn(0,width-1)
        while(read<count){
            val x0=lines[read];val y0=lines[read+1]
            var x1=lines[read+2];var y1=lines[read+3]
            val col=column(x0)
            var end=read+4
            var low=minOf(y0,y1);var high=maxOf(y0,y1)
            if(column(x1)==col && x1>=x0){
                while(end<count){
                    val nx0=lines[end];val ny0=lines[end+1]
                    val nx1=lines[end+2];val ny1=lines[end+3]
                    if(nx0!=x1 || ny0!=y1 || column(nx1)!=col || nx1<nx0)break
                    low=minOf(low,ny1);high=maxOf(high,ny1)
                    x1=nx1;y1=ny1;end+=4
                }
            }
            if(end==read+4){
                for(k in 0..3)lines[write+k]=lines[read+k]
            }else{
                // Keep flat runs as a horizontal segment, otherwise use a vertical envelope.
                val x=(x0+x1)*0.5f
                lines[write]=if(low==high)x0 else x
                lines[write+1]=low
                lines[write+2]=if(low==high)x1 else x
                lines[write+3]=high
            }
            write+=4;read=end
        }
        return write
    }
}
