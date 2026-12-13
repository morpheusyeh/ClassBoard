// 浏览器每次交付的音频帧长与传输块长不同。跨回调保留不足一块的样本，填满后再交给主线程。
class CallMicrophone extends AudioWorkletProcessor {
  constructor(){super();this.block=new Int16Array(1600);this.used=0}
  process(inputs){
    const samples=inputs[0][0];
    if(samples)for(const value of samples){
      this.block[this.used++]=Math.round(Math.max(-1,Math.min(1,value))*32767);
      if(this.used===this.block.length){
        this.port.postMessage(this.block.buffer,[this.block.buffer]);
        this.block=new Int16Array(1600);this.used=0;
      }
    }
    return true;
  }
}
registerProcessor('call-microphone',CallMicrophone);
