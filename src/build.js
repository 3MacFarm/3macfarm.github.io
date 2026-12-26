const fs=require('fs');
let h=fs.readFileSync('src/app.html','utf8');
const b=fs.readFileSync('src/mdbreader.bundle.js','utf8');
h=h.replace('<script>/*MDBREADER*/</script>',()=>'<script>'+b.replace(/<\/script/gi,'<\\/script')+'</script>');
fs.writeFileSync('index.html',h);
console.log('built',h.length);
