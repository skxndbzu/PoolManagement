import fs from 'node:fs'
import { questions,evaluate } from './suite.js'
const task=JSON.parse(fs.readFileSync(0,'utf8'))
if(task.rows){
 const bank=JSON.parse(fs.readFileSync('bank.json'))
 const result=evaluate(task.model,task.rows,bank,fs.readFileSync('bank.bin'))
 console.log(JSON.stringify(result))
}else console.log(JSON.stringify(questions(task.full)))
